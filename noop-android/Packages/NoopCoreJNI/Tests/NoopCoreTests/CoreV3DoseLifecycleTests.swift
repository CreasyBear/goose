import Foundation
import GooseBiohack
@testable import NoopCore
import XCTest

final class CoreV3DoseLifecycleTests: XCTestCase {
    func testSingleDoseCommitAlwaysWrites15MinReceiptAndUndoBoundary() async throws {
        let dir = try CoreV3TestSupport.makeScratchDir("core_v3_lifecycle")
        defer { try? FileManager.default.removeItem(at: dir) }
        let dbPath = dir.appendingPathComponent("goose_biohack.sqlite").path
        let nowMs: Int64 = 1_797_705_000_000
        let nowSec = nowMs / 1_000
        defer { Task { await CoreV3TestSupport.release(dbPath: dbPath) } }

        _ = try await CoreV3TestSupport.call(CoreV4OpName.biohackEnsureSchema, [
            "dbPath": dbPath, "zone": CoreV3TestSupport.utcZone, "nowEpochSec": nowSec,
        ])

        let draft: [String: Any] = [
            "requestId": "req_single_hand",
            "compoundId": "caffeine",
            "compoundName": "Caffeine",
            "amount": ["known": ["value": 120.0, "unit": "mg"]],
            "route": "ORAL",
            "formulation": "IMMEDIATE_RELEASE",
            "fedState": "AUTO",
            "site": ["notRecorded": [:]],
            "lot": ["notRecorded": [:]],
            "when": ["now": [:]],
            "note": "espresso",
            "zoneId": "UTC",
        ]
        let preview = try await CoreV3TestSupport.call(CoreV4OpName.gooseDoseCommitPreview, [
            "draft": draft, "lots": [], "nowMs": nowMs,
        ])
        let draftHash = try XCTUnwrap(preview["draftHash"] as? String)

        // Refusal: mismatched draftHash MUST fail
        let badHash = try await CoreV3TestSupport.call(CoreV4OpName.biohackCommitDose, [
            "dbPath": dbPath, "zone": CoreV3TestSupport.utcZone,
            "draft": draft, "draftHash": "00000000deadbeef", "tapEpochMs": nowMs,
        ])
        XCTAssertTrue((badHash["error"] as? String)?.contains("draftHashMismatch") == true)

        // Success: valid hash commits dose AND durable 15-min receipt
        let committed = try await CoreV3TestSupport.call(CoreV4OpName.biohackCommitDose, [
            "dbPath": dbPath, "zone": CoreV3TestSupport.utcZone,
            "draft": draft, "draftHash": draftHash, "tapEpochMs": nowMs,
        ])
        XCTAssertEqual(committed["status"] as? String, "COMMITTED")
        let receipt = try XCTUnwrap(committed["receipt"] as? [String: Any])
        let stackCapId = try XCTUnwrap(receipt["stackCaptureId"] as? String)

        // D2/D7: receipt MUST NOT appear in recoveryRead or flip hasPendingRecovery to true!
        let recRead = try await CoreV3TestSupport.call("biohack.recoveryRead", [
            "dbPath": dbPath, "zone": CoreV3TestSupport.utcZone, "nowEpochSec": nowSec,
        ])
        XCTAssertEqual((recRead["entries"] as? [String: String])?.count, 0)
        let pending = try await CoreV3TestSupport.call("biohack.hasPendingRecovery", ["dbPath": dbPath])
        XCTAssertEqual(pending["hasPendingRecovery"] as? Bool, false)

        // E4: openReceipts exposes receipt inside window, empty at 900,000 ms
        let open899 = try await CoreV3TestSupport.call(CoreV4OpName.biohackOpenReceipts, [
            "dbPath": dbPath, "zone": CoreV3TestSupport.utcZone, "nowMs": nowMs + 899_999,
        ])
        XCTAssertEqual((open899["receipts"] as? [[String: Any]])?.count, 1)
        let open900 = try await CoreV3TestSupport.call(CoreV4OpName.biohackOpenReceipts, [
            "dbPath": dbPath, "zone": CoreV3TestSupport.utcZone, "nowMs": nowMs + 900_000,
        ])
        XCTAssertEqual((open900["receipts"] as? [[String: Any]])?.count, 0)

        // Undo boundary: 900,000 ms is expired
        let expiredUndo = try await CoreV3TestSupport.call("biohack.undoStackBatch", [
            "dbPath": dbPath, "zone": CoreV3TestSupport.utcZone,
            "stackCaptureId": stackCapId, "nowMs": nowMs + 900_000,
        ])
        XCTAssertEqual(expiredUndo["status"] as? String, "EXPIRED")

        // Undo at 899,999 ms succeeds!
        let okUndo = try await CoreV3TestSupport.call("biohack.undoStackBatch", [
            "dbPath": dbPath, "zone": CoreV3TestSupport.utcZone,
            "stackCaptureId": stackCapId, "nowMs": nowMs + 899_999,
        ])
        XCTAssertEqual(okUndo["status"] as? String, "UNDONE")

        // P2: Post-undo replay of same requestId MUST report UNDONE (not live REPLAYED!)
        let postUndoRetry = try await CoreV3TestSupport.call(CoreV4OpName.biohackCommitDose, [
            "dbPath": dbPath, "zone": CoreV3TestSupport.utcZone,
            "draft": draft, "draftHash": draftHash, "tapEpochMs": nowMs + 5_000,
        ])
        XCTAssertEqual(postUndoRetry["status"] as? String, "UNDONE")
    }

    func testP01NowHashRolloverAndRetryAndP16NoAutoLotDebitAndP19UnknownReceipt() async throws {
        let dir = try CoreV3TestSupport.makeScratchDir("core_v3_r2_audit")
        defer { try? FileManager.default.removeItem(at: dir) }
        let dbPath = dir.appendingPathComponent("goose_biohack.sqlite").path
        defer { Task { await CoreV3TestSupport.release(dbPath: dbPath) } }

        // 2026-12-20 03:59:00 UTC (1 min before 04:00 biological day rollover!)
        let t0359Ms: Int64 = 1_797_739_140_000
        let t0401Ms: Int64 = t0359Ms + 120_000
        // 2026-12-20 12:00:00 UTC (mid-day)
        let tNoonMs: Int64 = 1_797_768_000_000
        _ = try await CoreV3TestSupport.call(CoreV4OpName.biohackEnsureSchema, [
            "dbPath": dbPath, "zone": CoreV3TestSupport.utcZone, "nowEpochSec": tNoonMs / 1_000,
        ])

        // Seed an active BPC-157 vial AND a Semaglutide vial.
        let bpcLot = try InventoryLot(
            id: "lot_bpc_active", compoundId: "bpc_157", label: "bpc", mode: .vialReconstitution,
            initialAmount: 5.0, remainingAmount: 5.0, lowThreshold: 1.0, unitLabel: "mg",
            vialMg: 5.0, diluentMl: 2.0, expiresAtEpochSec: tNoonMs / 1_000 + 86_400 * 30,
            isActiveDraw: true, updatedAtEpochSec: tNoonMs / 1_000)
        let semaLot = try InventoryLot(
            id: "lot_sema_other", compoundId: "semaglutide_sc", label: "sema", mode: .vialReconstitution,
            initialAmount: 5.0, remainingAmount: 5.0, lowThreshold: 1.0, unitLabel: "mg",
            vialMg: 5.0, diluentMl: 2.0, expiresAtEpochSec: tNoonMs / 1_000 + 86_400 * 30,
            isActiveDraw: true, updatedAtEpochSec: tNoonMs / 1_000)
        for lot in [bpcLot, semaLot] {
            _ = try await CoreV3TestSupport.call("biohack.supplyWrite", [
                "dbPath": dbPath, "zone": CoreV3TestSupport.utcZone, "nowEpochSec": tNoonMs / 1_000,
                "op": "saveInventoryLot", "payloadJson": try BiohackJsonCodec.encodeInventoryLot(lot),
            ])
        }

        // P0-1: Preview at T, tap at T + 3s and T + 10 min (same biological day) -> COMMITTED / REPLAYED!
        let draftNow: [String: Any] = [
            "requestId": "req_p01_1",
            "compoundId": "bpc_157",
            "compoundName": "BPC-157",
            "amount": ["known": ["value": 0.25, "unit": "mg"]],
            "route": "SUBCUTANEOUS",
            "formulation": "IMMEDIATE_RELEASE",
            "fedState": "AUTO",
            "site": ["notRecorded": [:]],
            "lot": ["notRecorded": [:]],
            "when": ["now": [:]],
            "note": "",
            "zoneId": "UTC",
        ]
        let prevNow = try await CoreV3TestSupport.call(CoreV4OpName.gooseDoseCommitPreview, [
            "draft": draftNow, "lots": [], "nowMs": tNoonMs,
        ])
        let hashNow = try XCTUnwrap(prevNow["draftHash"] as? String)
        let tap3s = try await CoreV3TestSupport.call(CoreV4OpName.biohackCommitDose, [
            "dbPath": dbPath, "zone": CoreV3TestSupport.utcZone,
            "draft": draftNow, "draftHash": hashNow, "tapEpochMs": tNoonMs + 3_000,
        ])
        XCTAssertEqual(tap3s["status"] as? String, "COMMITTED", "P0-1: tap +3s same bio day must commit")
        let retry10m = try await CoreV3TestSupport.call(CoreV4OpName.biohackCommitDose, [
            "dbPath": dbPath, "zone": CoreV3TestSupport.utcZone,
            "draft": draftNow, "draftHash": hashNow, "tapEpochMs": tNoonMs + 600_000,
        ])
        XCTAssertEqual(retry10m["status"] as? String, "REPLAYED", "P0-1: retry +10min same bio day must hit idempotency check")

        // P1-6: lot == .notRecorded MUST NOT debit the active BPC-157 vial!
        let recObj = try XCTUnwrap(tap3s["receipt"] as? [String: Any])
        let effects = try XCTUnwrap(recObj["stockLotEffects"] as? [[String: Any]])
        XCTAssertEqual(effects.first?["appliedLot"] as? Double, 0.0, "P1-6: .notRecorded must debit 0 from vials")
        XCTAssertTrue(effects.first?["lotId"] == nil || effects.first?["lotId"] is NSNull)
        let lotAfter = try await CoreV3TestSupport.call("biohack.supplyRead", [
            "dbPath": dbPath, "zone": CoreV3TestSupport.utcZone, "nowEpochSec": tNoonMs / 1_000,
            "op": "getInventoryLot", "id": "lot_bpc_active",
        ])
        let lotAfterObj = try BiohackJsonCodec.decodeInventoryLot(try XCTUnwrap(lotAfter["payloadJson"] as? String))
        XCTAssertEqual(lotAfterObj.remainingAmount, 5.0, accuracy: 1e-9, "P1-6: vial balance must stay untouched")

        // P0-1: Preview at 03:59, tap at 04:01 (biological day rollover) -> draftHashMismatch!
        var rolloverDraft = draftNow
        rolloverDraft["requestId"] = "req_p01_rollover"
        let prev0359 = try await CoreV3TestSupport.call(CoreV4OpName.gooseDoseCommitPreview, [
            "draft": rolloverDraft, "lots": [], "nowMs": t0359Ms,
        ])
        let hash0359 = try XCTUnwrap(prev0359["draftHash"] as? String)
        let tap0401 = try await CoreV3TestSupport.call(CoreV4OpName.biohackCommitDose, [
            "dbPath": dbPath, "zone": CoreV3TestSupport.utcZone,
            "draft": rolloverDraft, "draftHash": hash0359, "tapEpochMs": t0401Ms,
        ])
        XCTAssertTrue((tap0401["error"] as? String)?.contains("draftHashMismatch") == true,
                      "P0-1: crossing 04:00 rollover must force redraw")

        // P1-7: commitDose refuses wrong-compound lot and nonexistent lot with 0 vial debit!
        var wrongLotDraft = draftNow
        wrongLotDraft["requestId"] = "req_p17_wrong"
        wrongLotDraft["lot"] = ["confirmed": ["lotId": "lot_sema_other", "source": "userPicked"]]
        let wrongLotCommit = try await CoreV3TestSupport.call(CoreV4OpName.biohackCommitDose, [
            "dbPath": dbPath, "zone": CoreV3TestSupport.utcZone,
            "draft": wrongLotDraft, "draftHash": "ignored", "tapEpochMs": tNoonMs,
        ])
        XCTAssertTrue((wrongLotCommit["error"] as? String)?.contains("lotCompoundMismatch") == true)

        var missingLotDraft = draftNow
        missingLotDraft["requestId"] = "req_p17_missing"
        missingLotDraft["lot"] = ["confirmed": ["lotId": "lot_does_not_exist", "source": "userPicked"]]
        let missingLotCommit = try await CoreV3TestSupport.call(CoreV4OpName.biohackCommitDose, [
            "dbPath": dbPath, "zone": CoreV3TestSupport.utcZone,
            "draft": missingLotDraft, "draftHash": "ignored", "tapEpochMs": tNoonMs,
        ])
        XCTAssertTrue((missingLotCommit["error"] as? String)?.contains("unknownLot") == true)

        // P1-9: unrecorded amount prints "(amount not recorded)" in openReceipts (NEVER "0 mg")
        var unknownAmtDraft = draftNow
        unknownAmtDraft["requestId"] = "req_p19_unk"
        unknownAmtDraft["amount"] = ["unrecorded": [:]]
        let prevUnk = try await CoreV3TestSupport.call(CoreV4OpName.gooseDoseCommitPreview, [
            "draft": unknownAmtDraft, "lots": [], "nowMs": tNoonMs,
        ])
        let hashUnk = try XCTUnwrap(prevUnk["draftHash"] as? String)
        let commitUnk = try await CoreV3TestSupport.call(CoreV4OpName.biohackCommitDose, [
            "dbPath": dbPath, "zone": CoreV3TestSupport.utcZone,
            "draft": unknownAmtDraft, "draftHash": hashUnk, "tapEpochMs": tNoonMs,
        ])
        XCTAssertEqual(commitUnk["status"] as? String, "COMMITTED")
        let openRec = try await CoreV3TestSupport.call(CoreV4OpName.biohackOpenReceipts, [
            "dbPath": dbPath, "zone": CoreV3TestSupport.utcZone, "nowMs": tNoonMs + 1_000,
        ])
        let recs = try XCTUnwrap(openRec["receipts"] as? [[String: Any]])
        let unkSentence = recs.compactMap { $0["sentence"] as? String }.first { $0.contains("BPC-157") && $0.contains("not recorded") }
        XCTAssertNotNil(unkSentence, "P1-9: openReceipts must say '(amount not recorded)', never '0 mg': \(recs)")

        // P2: Duplicate slot commit returns typed ALREADY_LOGGED (not raw SQLite UNIQUE error)
        var slotDraft = draftNow
        slotDraft["requestId"] = "req_slot_1"
        slotDraft["slot"] = ["scheduleId": "s_dup", "slotKey": "sched:s_dup:2026-12-20", "programId": "p1", "scheduleStepIndex": 0]
        let prevSlot = try await CoreV3TestSupport.call(CoreV4OpName.gooseDoseCommitPreview, [
            "draft": slotDraft, "lots": [], "nowMs": tNoonMs,
        ])
        let hashSlot = try XCTUnwrap(prevSlot["draftHash"] as? String)
        let firstSlot = try await CoreV3TestSupport.call(CoreV4OpName.biohackCommitDose, [
            "dbPath": dbPath, "zone": CoreV3TestSupport.utcZone,
            "draft": slotDraft, "draftHash": hashSlot, "tapEpochMs": tNoonMs,
        ])
        XCTAssertEqual(firstSlot["status"] as? String, "COMMITTED")
        var slotDraft2 = slotDraft
        slotDraft2["requestId"] = "req_slot_2"
        let prevSlot2 = try await CoreV3TestSupport.call(CoreV4OpName.gooseDoseCommitPreview, [
            "draft": slotDraft2, "lots": [], "nowMs": tNoonMs,
        ])
        let dupSlot = try await CoreV3TestSupport.call(CoreV4OpName.biohackCommitDose, [
            "dbPath": dbPath, "zone": CoreV3TestSupport.utcZone,
            "draft": slotDraft2, "draftHash": try XCTUnwrap(prevSlot2["draftHash"] as? String), "tapEpochMs": tNoonMs,
        ])
        XCTAssertEqual(dupSlot["status"] as? String, "ALREADY_LOGGED")
    }

    func testP13DynamicClockZoneP14UpdateClearsAndP15UpdateExpiredLot() async throws {
        let dir = try CoreV3TestSupport.makeScratchDir("core_v3_r2_store")
        defer { try? FileManager.default.removeItem(at: dir) }
        let dbPath = dir.appendingPathComponent("goose_biohack.sqlite").path
        defer { Task { await CoreV3TestSupport.release(dbPath: dbPath) } }

        let t0: Int64 = 1_797_700_000
        let t3d: Int64 = t0 + 86_400 * 3
        _ = try await CoreV3TestSupport.call(CoreV4OpName.biohackEnsureSchema, [
            "dbPath": dbPath, "zone": CoreV3TestSupport.utcZone, "nowEpochSec": t0,
        ])

        // P1-3: 3 days later in +08:00 on the SAME cached store -> offset MUST be 28800, suppression MUST be t3d!
        let laterDose = #"{"id":"d_tz","compoundId":"caffeine","compoundName":"Caffeine","doseMg":100,"takenAtEpochSec":\#(t3d),"halfLifeHours":5.5,"doseAmount":100,"doseUnit":"MG","route":"ORAL","formulation":"IMMEDIATE_RELEASE","fedState":"AUTO","doseUnknown":false,"sourceKind":"MANUAL","userModified":false}"#
        _ = try await CoreV3TestSupport.call("biohack.doseWrite", [
            "dbPath": dbPath, "zone": CoreV3TestSupport.perthZone, "nowEpochSec": t3d,
            "op": "logDose", "payloadJson": laterDose,
        ])
        let loadedTz = try await CoreV3TestSupport.call("biohack.doseRead", [
            "dbPath": dbPath, "zone": CoreV3TestSupport.perthZone, "nowEpochSec": t3d,
            "op": "getDoseById", "id": "d_tz",
        ])
        let decodedTz = try BiohackJsonCodec.decodeDose(try XCTUnwrap(loadedTz["payloadJson"] as? String))
        XCTAssertEqual(decodedTz.utcOffsetSeconds, 28_800, "P1-3: cached store must use current op zone (+08:00)")

        _ = try await CoreV3TestSupport.call("biohack.foodDoseSync", [
            "dbPath": dbPath, "zone": CoreV3TestSupport.perthZone, "nowEpochSec": t3d,
            "op": "suppressExternalRef", "externalRefId": "food:later:1", "reason": "USER_DELETED",
        ])
        let sups = try await CoreV3TestSupport.call("biohack.foodDoseSync.read", [
            "dbPath": dbPath, "zone": CoreV3TestSupport.perthZone, "nowEpochSec": t3d,
            "op": "listFoodSuppressions",
        ])
        let firstSup = try BiohackJsonCodec.decodeFoodSuppression(try XCTUnwrap((sups["payloadsJson"] as? [String])?.first))
        XCTAssertEqual(firstSup.suppressedAtEpochSec, t3d, "P1-3: cached store must use current op clock")

        // P1-4: explicit note:"" & overrideHalfLifeHours:null clear; site change clears stale acceptedSuggestion!
        let expLot = try InventoryLot(
            id: "lot_u_exp", compoundId: "bpc_157", label: "u", mode: .vialReconstitution,
            initialAmount: 5.0, remainingAmount: 5.0, lowThreshold: 1.0, unitLabel: "mg",
            vialMg: 5.0, diluentMl: 2.0, expiresAtEpochSec: t0 + 86_400, isActiveDraw: true, updatedAtEpochSec: t0)
        _ = try await CoreV3TestSupport.call("biohack.supplyWrite", [
            "dbPath": dbPath, "zone": CoreV3TestSupport.utcZone, "nowEpochSec": t0,
            "op": "saveInventoryLot", "payloadJson": try BiohackJsonCodec.encodeInventoryLot(expLot),
        ])
        let initialDose = try DoseEvent(
            "d_edit", "bpc_157", "BPC-157", 0.25, t0, 4.0,
            doseAmount: 0.25, doseUnit: .mg, route: .subcutaneous, note: "original note",
            overrideHalfLifeHours: 6.0, injectionSite: .abdomenUL,
            injectionSiteSource: InjectionSiteProvenance.acceptedSuggestion.rawValue, lotId: "lot_u_exp")
        _ = try await CoreV3TestSupport.call("biohack.doseWrite", [
            "dbPath": dbPath, "zone": CoreV3TestSupport.utcZone, "nowEpochSec": t0,
            "op": "logDose", "payloadJson": try BiohackJsonCodec.encodeDose(initialDose),
        ])

        let clearPatch = #"{"id":"d_edit","compoundId":"bpc_157","compoundName":"BPC-157","doseMg":0.25,"takenAtEpochSec":\#(t0),"halfLifeHours":4.0,"doseAmount":0.25,"doseUnit":"MG","route":"SUBCUTANEOUS","formulation":"IMMEDIATE_RELEASE","fedState":"AUTO","doseUnknown":false,"note":"","overrideHalfLifeHours":null,"injectionSite":"LEFT_QUAD","sourceKind":"MANUAL","userModified":false}"#
        let editOk = try await CoreV3TestSupport.call("biohack.doseWrite", [
            "dbPath": dbPath, "zone": CoreV3TestSupport.utcZone, "nowEpochSec": t0,
            "op": "updateDose", "payloadJson": clearPatch,
        ])
        XCTAssertEqual(editOk["ok"] as? Bool, true)
        let afterEditRaw = try await CoreV3TestSupport.call("biohack.doseRead", [
            "dbPath": dbPath, "zone": CoreV3TestSupport.utcZone, "nowEpochSec": t0,
            "op": "getDoseById", "id": "d_edit",
        ])
        let afterEdit = try BiohackJsonCodec.decodeDose(try XCTUnwrap(afterEditRaw["payloadJson"] as? String))
        XCTAssertEqual(afterEdit.note, "", "P1-4: explicit note:\"\" must clear note")
        XCTAssertNil(afterEdit.overrideHalfLifeHours, "P1-4: explicit overrideHalfLifeHours:null must clear override")
        XCTAssertEqual(afterEdit.injectionSite, .leftQuad)
        XCTAssertNil(afterEdit.injectionSiteSource, "P1-4: changing site without source must clear stale acceptedSuggestion")

        // P1-5: a page that asks "Was it taken from this vial?" is refused with expiredLot when an edit moves a dose past the last day.
        let movePastExpiry = #"{"id":"d_edit","compoundId":"bpc_157","compoundName":"BPC-157","doseMg":0.25,"takenAtEpochSec":\#(t0 + 86_400 * 6),"halfLifeHours":4.0,"doseAmount":0.25,"doseUnit":"MG","route":"SUBCUTANEOUS","formulation":"IMMEDIATE_RELEASE","fedState":"AUTO","doseUnknown":false,"sourceKind":"MANUAL","userModified":false}"#
        let moveRefused = try await CoreV3TestSupport.call("biohack.doseWrite", [
            "dbPath": dbPath, "zone": CoreV3TestSupport.utcZone, "nowEpochSec": t0,
            "op": "updateDose", "payloadJson": movePastExpiry, "takenFromVial": false,
        ])
        let moveRefusal = try XCTUnwrap(moveRefused["refusal"] as? [String: Any], "P1-5: updateDose past expiry must be refused")
        XCTAssertEqual(moveRefusal["reason"] as? String, "expiredLot")
        XCTAssertEqual(moveRefusal["lotId"] as? String, "lot_u_exp")
    }

    func testExpiredLotRefusalAtTakenAtAndBackfillBeforeExpiry() async throws {
        let dir = try CoreV3TestSupport.makeScratchDir("core_v3_lot")
        defer { try? FileManager.default.removeItem(at: dir) }
        let dbPath = dir.appendingPathComponent("goose_biohack.sqlite").path
        let expirySec: Int64 = 1_797_600_000
        let afterExpiry = expirySec + 86_400
        defer { Task { await CoreV3TestSupport.release(dbPath: dbPath) } }

        _ = try await CoreV3TestSupport.call(CoreV4OpName.biohackEnsureSchema, [
            "dbPath": dbPath, "zone": CoreV3TestSupport.utcZone, "nowEpochSec": afterExpiry,
        ])
        let lot = try InventoryLot(
            id: "lot_exp_test", compoundId: "bpc_157", label: "exp", mode: .vialReconstitution,
            initialAmount: 5.0, remainingAmount: 5.0, lowThreshold: 1.0, unitLabel: "mg",
            vialMg: 5.0, diluentMl: 2.0, reconstitutedAtEpochSec: expirySec - 86_400 * 7,
            expiresAtEpochSec: expirySec, isActiveDraw: true, updatedAtEpochSec: expirySec - 86_400)
        _ = try await CoreV3TestSupport.call("biohack.supplyWrite", [
            "dbPath": dbPath, "zone": CoreV3TestSupport.utcZone, "nowEpochSec": afterExpiry,
            "op": "saveInventoryLot", "payloadJson": try BiohackJsonCodec.encodeInventoryLot(lot),
        ])

        // D5: a dose after the last day is asked about, on a page that can ask.
        let badDose = try DoseEvent(
            "d_after_exp", "bpc_157", "BPC-157", 0.25, afterExpiry, 4.0,
            doseAmount: 0.25, doseUnit: .mg, route: .subcutaneous, lotId: "lot_exp_test")
        let refused = try await CoreV3TestSupport.call("biohack.doseWrite", [
            "dbPath": dbPath, "zone": CoreV3TestSupport.utcZone, "nowEpochSec": afterExpiry,
            "op": "logDose", "payloadJson": try BiohackJsonCodec.encodeDose(badDose), "takenFromVial": false,
        ])
        let refusal = try XCTUnwrap(refused["refusal"] as? [String: Any])
        XCTAssertEqual(refusal["reason"] as? String, "expiredLot")
        XCTAssertEqual(refusal["lotId"] as? String, "lot_exp_test")

        // "Was it taken from this vial?" The preview says to ask, and with a yes there is nothing against the dose. It is saved.
        XCTAssertEqual(refusal["asksIfTaken"] as? Bool, true)
        func preview(_ yes: Bool) async throws -> [String: Any] {
            var draft: [String: Any] = [
                "requestId": "exp-yes", "compoundId": "bpc_157", "compoundName": "BPC-157",
                "amount": ["known": ["value": 6.0, "unit": "mg"]], "route": "SUBCUTANEOUS", "formulation": "IMMEDIATE_RELEASE",
                "fedState": "AUTO", "site": ["notRecorded": [:]],
                "lot": ["confirmed": ["lotId": "lot_exp_test", "source": "userPicked"]], "when": ["now": [:]], "note": "", "zoneId": "UTC",
            ]
            if yes { draft["takenFromVial"] = true }
            let vial: [String: Any] = [
                "id": "lot_exp_test", "compoundId": "bpc_157", "label": "exp", "mode": "VIAL_RECONSTITUTION", "initialAmount": 5.0,
                "remainingAmount": 5.0, "unitLabel": "mg", "vialMg": 5.0, "diluentMl": 2.0, "expiresAtEpochSec": expirySec,
            ]
            var answer = try await CoreV3TestSupport.call(CoreV4OpName.gooseDoseCommitPreview, [
                "draft": draft, "lots": [vial], "nowMs": afterExpiry * 1_000, "zone": CoreV3TestSupport.utcZone,
            ])
            answer["draft"] = draft
            return answer
        }
        let question = try await preview(false)
        XCTAssertEqual(question["blockers"] as? [String], ["expiredLot"], "\(question)")
        XCTAssertEqual(question["asksIfTaken"] as? Bool, true)
        let yes = try await preview(true)
        XCTAssertEqual(yes["blockers"] as? [String], [], "\(yes)")
        XCTAssertNil(yes["asksIfTaken"])
        let saved = try await CoreV3TestSupport.call("biohack.commitDose", [
            "dbPath": dbPath, "zone": CoreV3TestSupport.utcZone, "draft": try XCTUnwrap(yes["draft"]),
            "draftHash": try XCTUnwrap(yes["draftHash"]), "tapEpochMs": afterExpiry * 1_000,
        ])
        XCTAssertEqual(saved["status"] as? String, "COMMITTED", "\(saved)")
        let effect = try XCTUnwrap(((saved["receipt"] as? [String: Any])?["stockLotEffects"] as? [[String: Any]])?.first)
        XCTAssertEqual(effect["lotCountedShort"] as? Double, 1)
        let undone = try await CoreV3TestSupport.call("biohack.undo", [
            "dbPath": dbPath, "zone": CoreV3TestSupport.utcZone, "nowEpochMs": afterExpiry * 1_000 + 1,
            "operationId": try XCTUnwrap((saved["receipt"] as? [String: Any])?["operationId"]),
        ])
        XCTAssertEqual(undone["answer"] as? String, "done")

        // A tray with food in it has no place for the yes. Its page showed what the preview said, and the tap stores the dose with its vial.
        let tray = try await CoreV3TestSupport.call("biohack.commitDoseStack", [
            "dbPath": dbPath, "zone": CoreV3TestSupport.utcZone, "requestId": "tray", "tapEpochMs": afterExpiry * 1_000,
            "items": [["draft": try XCTUnwrap(question["draft"]), "draftHash": try XCTUnwrap(question["draftHash"])]],
        ])
        XCTAssertEqual(tray["status"] as? String, "COMMITTED", "\(tray)")
        let ofTray = try XCTUnwrap(((tray["receipt"] as? [String: Any])?["stockLotEffects"] as? [[String: Any]])?.first)
        XCTAssertEqual(ofTray["lotCountedShort"] as? Double, 1)
        let trayUndone = try await CoreV3TestSupport.call("biohack.undoStackBatch", [
            "dbPath": dbPath, "zone": CoreV3TestSupport.utcZone, "stackCaptureId": "stackcap:tray", "nowMs": afterExpiry * 1_000 + 1,
        ])
        XCTAssertEqual(trayUndone["status"] as? String, "UNDONE")

        // D5: Backfilling a dose drawn on its last day succeeds, also one drawn later that day than the hour it was mixed at.
        let goodDose = try DoseEvent(
            "d_before_exp", "bpc_157", "BPC-157", 0.25, expirySec + 3_600, 4.0,
            doseAmount: 0.25, doseUnit: .mg, route: .subcutaneous, lotId: "lot_exp_test")
        let accepted = try await CoreV3TestSupport.call("biohack.doseWrite", [
            "dbPath": dbPath, "zone": CoreV3TestSupport.utcZone, "nowEpochSec": afterExpiry,
            "op": "logDose", "payloadJson": try BiohackJsonCodec.encodeDose(goodDose),
        ])
        XCTAssertEqual(accepted["changed"] as? Bool, true)
    }

    /// SUPPLY-055: a closed vial is refused in the preview, at the save and on an edit, and the answer says why as a value.
    func testAClosedVialIsRefusedAndTheAnswerSaysWhichVialAndWhy() async throws {
        let dir = try CoreV3TestSupport.makeScratchDir("core_v3_vial_rule")
        defer { try? FileManager.default.removeItem(at: dir) }
        let dbPath = dir.appendingPathComponent("goose_biohack.sqlite").path
        let nowSec: Int64 = 1_797_755_400
        defer { Task { await CoreV3TestSupport.release(dbPath: dbPath) } }
        let base: [String: Any] = ["dbPath": dbPath, "zone": CoreV3TestSupport.utcZone, "nowEpochSec": nowSec]
        func call(_ op: String, _ extra: [String: Any]) async throws -> [String: Any] {
            try await CoreV3TestSupport.call(op, base.merging(extra) { $1 })
        }
        _ = try await call(CoreV4OpName.biohackEnsureSchema, [:])
        let shut = try InventoryLot(
            id: "lot_shut", compoundId: "bpc_157", label: "Old vial", mode: .vialReconstitution, initialAmount: 5.0, remainingAmount: 5.0,
            unitLabel: "mg", vialMg: 5.0, diluentMl: 2.0, isActiveDraw: false, updatedAtEpochSec: nowSec)
        let shutJson = try BiohackJsonCodec.encodeInventoryLot(shut)
        _ = try await call("biohack.supplyWrite", ["op": "saveInventoryLot", "payloadJson": shutJson])

        let draft: [String: Any] = [
            "requestId": "req_shut", "compoundId": "bpc_157", "compoundName": "BPC-157",
            "amount": ["known": ["value": 0.25, "unit": "mg"]],
            "route": "SUBCUTANEOUS", "formulation": "IMMEDIATE_RELEASE", "fedState": "AUTO",
            "site": ["notRecorded": [:]], "lot": ["confirmed": ["lotId": "lot_shut", "source": "userPicked"]],
            "when": ["now": [:]], "note": "", "zoneId": "UTC",
        ]
        let preview = try await CoreV3TestSupport.call(CoreV4OpName.gooseDoseCommitPreview, [
            "draft": draft, "lots": [try XCTUnwrap(try JSONSerialization.jsonObject(with: Data(shutJson.utf8)) as? [String: Any])],
            "nowMs": nowSec * 1_000,
        ])
        XCTAssertEqual(preview["blockers"] as? [String], ["lotClosed"])
        // Android reads the preview strictly, so a key it does not know would stop every dose, not only this one.
        XCTAssertTrue(Set(preview.keys).isSubset(of: ["draftHash", "sentence", "spoken", "draw", "blockers"]), "\(preview.keys)")

        func assertShut(_ answer: [String: Any], line: UInt = #line) throws {
            let refusal = try XCTUnwrap(answer["refusal"] as? [String: Any], "\(answer)", line: line)
            XCTAssertEqual(refusal["reason"] as? String, "lotClosed", line: line)
            XCTAssertEqual(refusal["lotId"] as? String, "lot_shut", line: line)
            XCTAssertEqual(refusal["lotLabel"] as? String, "Old vial", line: line)
            XCTAssertEqual(refusal["compoundId"] as? String, "bpc_157", line: line)
        }
        try assertShut(try await call(CoreV4OpName.biohackCommitDose, [
            "draft": draft, "draftHash": try XCTUnwrap(preview["draftHash"] as? String), "tapEpochMs": nowSec * 1_000,
        ]))
        func dose(lot: String?) throws -> String {
            try BiohackJsonCodec.encodeDose(try DoseEvent(
                "d_shut", "bpc_157", "BPC-157", 0.25, nowSec, 4.0, doseAmount: 0.25, doseUnit: .mg, route: .subcutaneous, lotId: lot))
        }
        let logged = try await call("biohack.doseWrite", ["op": "logDose", "payloadJson": try dose(lot: nil)])
        XCTAssertEqual(logged["changed"] as? Bool, true)
        try assertShut(try await call("biohack.doseWrite", ["op": "updateDose", "payloadJson": try dose(lot: "lot_shut")]))
    }

    func testAnAcceptedSuggestionOfASiteCountsInTheRotation() throws {
        let nowMs: Int64 = 1_797_705_000_000

        // CW2 P1-8: confirmed `.acceptedSuggestion` rows MUST count in rotation history so following advice actually rotates.
        let suggestionDose = try DoseEvent(
            "d_sug", "bpc_157", "BPC-157", 0.25, nowMs / 1_000 - 3_600, 4.0,
            doseAmount: 0.25, doseUnit: .mg, route: .subcutaneous,
            injectionSite: .abdomenUL, injectionSiteSource: InjectionSiteProvenance.acceptedSuggestion.rawValue)
        let status = InjectionSiteRotationAdvisor.rotationStatus(
            route: .subcutaneous, history: [suggestionDose], nowEpochSec: nowMs / 1_000, zone: .utc)
        XCTAssertEqual(status.lastUsedSite, .abdomenUL)
        XCTAssertEqual(status.isCooldownSatisfied, true)
        XCTAssertEqual(status.historyState, .known)
        XCTAssertNotEqual(status.recommendedSite, .abdomenUL)
    }

    func testDoseWriteStackDeleteByIdsConfirmStackAndUndoRestore() async throws {
        let dir = try CoreV3TestSupport.makeScratchDir("core_v3_stack")
        defer { try? FileManager.default.removeItem(at: dir) }
        let dbPath = dir.appendingPathComponent("goose_biohack.sqlite").path
        let nowMs: Int64 = 1_797_705_000_000
        let nowSec = nowMs / 1_000
        defer { Task { await CoreV3TestSupport.release(dbPath: dbPath) } }

        _ = try await CoreV3TestSupport.call(CoreV4OpName.biohackEnsureSchema, [
            "dbPath": dbPath, "zone": CoreV3TestSupport.utcZone, "nowEpochSec": nowSec,
        ])

        // D8: logDose returns changed: true first, changed: false on identical replay
        let d1 = try DoseEvent("d_stack_1", "caffeine", "Caffeine", 100, nowSec - 100, 5.5, doseAmount: 100, doseUnit: .mg)
        let d1Json = try BiohackJsonCodec.encodeDose(d1)
        let first = try await CoreV3TestSupport.call("biohack.doseWrite", [
            "dbPath": dbPath, "zone": CoreV3TestSupport.utcZone, "nowEpochSec": nowSec,
            "op": "logDose", "payloadJson": d1Json,
        ])
        XCTAssertEqual(first["changed"] as? Bool, true)
        let second = try await CoreV3TestSupport.call("biohack.doseWrite", [
            "dbPath": dbPath, "zone": CoreV3TestSupport.utcZone, "nowEpochSec": nowSec,
            "op": "logDose", "payloadJson": d1Json,
        ])
        XCTAssertEqual(second["changed"] as? Bool, false)

        // doseWrite.stack + refusal
        let s1 = try DoseEvent("d_grp_1", "l_theanine", "L-Theanine", 200, nowSec, 1.1, doseAmount: 200, doseUnit: .mg)
        let sOk = try await CoreV3TestSupport.call("biohack.doseWrite.stack", [
            "dbPath": dbPath, "zone": CoreV3TestSupport.utcZone, "nowEpochSec": nowSec,
            "recipeName": "Focus", "recipeSignature": "l_theanine:200",
            "eventsJson": [try BiohackJsonCodec.encodeDose(s1)],
        ])
        XCTAssertEqual(sOk["ok"] as? Bool, true)
        let sBad = try await CoreV3TestSupport.call("biohack.doseWrite.stack", [
            "dbPath": dbPath, "zone": CoreV3TestSupport.utcZone, "nowEpochSec": nowSec,
            "recipeName": "", "recipeSignature": "bad", "eventsJson": [],
        ])
        XCTAssertNotNil(sBad["error"])

        // doseUndo & doseUndo.restore
        let undoRes = try await CoreV3TestSupport.call("biohack.doseUndo", [
            "dbPath": dbPath, "zone": CoreV3TestSupport.utcZone, "nowEpochSec": nowSec,
            "id": "d_stack_1", "operationId": "op_u1",
        ])
        XCTAssertEqual(undoRes["changed"] as? Bool, true)
        let restoreRes = try await CoreV3TestSupport.call("biohack.doseUndo.restore", [
            "dbPath": dbPath, "zone": CoreV3TestSupport.utcZone, "nowEpochSec": nowSec,
            "id": "d_stack_1", "operationId": "op_u1",
        ])
        XCTAssertEqual(restoreRes["changed"] as? Bool, true)
        let restoreBad = try await CoreV3TestSupport.call("biohack.doseUndo.restore", [
            "dbPath": dbPath, "zone": CoreV3TestSupport.utcZone, "nowEpochSec": nowSec,
            "id": "d_stack_1", "operationId": "wrong_op",
        ])
        XCTAssertEqual(restoreBad["changed"] as? Bool, false)

        // deleteDosesByIds success & refusal (missing id)
        let delBad = try await CoreV3TestSupport.call("biohack.deleteDosesByIds", [
            "dbPath": dbPath, "zone": CoreV3TestSupport.utcZone, "nowEpochSec": nowSec,
            "ids": ["d_stack_1", "does_not_exist"], "operationId": "op_del_bad",
        ])
        XCTAssertNotNil(delBad["error"])
        let delOk = try await CoreV3TestSupport.call("biohack.deleteDosesByIds", [
            "dbPath": dbPath, "zone": CoreV3TestSupport.utcZone, "nowEpochSec": nowSec,
            "ids": ["d_stack_1"], "operationId": "op_del_ok",
        ])
        XCTAssertEqual((delOk["deletedDoseIds"] as? [String]), ["d_stack_1"])

        // confirmScheduledStack success & refusal
        let cOk = try await CoreV3TestSupport.call("biohack.confirmScheduledStack", [
            "dbPath": dbPath, "zone": CoreV3TestSupport.utcZone,
            "commitUtcMs": nowMs, "stackCaptureId": "sc_test_1",
            "items": [[
                "scheduleId": "sch1", "slotKey": "sched:sch1:2026-12-20",
                "doseId": "d_cs_1", "compoundId": "caffeine",
                "doseAmount": 100.0, "doseUnit": "MG", "route": "ORAL", "takenAtEpochSec": nowSec,
            ]],
        ])
        XCTAssertEqual(cOk["status"] as? String, "COMMITTED")
        let cBad = try await CoreV3TestSupport.call("biohack.confirmScheduledStack", ["dbPath": dbPath])
        XCTAssertNotNil(cBad["error"])

        // doseRead.window success & refusal
        let win = try await CoreV3TestSupport.call("biohack.doseRead.window", [
            "dbPath": dbPath, "zone": CoreV3TestSupport.utcZone, "nowEpochSec": nowSec,
            "startEpochSec": nowSec - 3_600, "endEpochSec": nowSec + 3_600,
        ])
        XCTAssertNil(win["error"])
        let winBad = try await CoreV3TestSupport.call("biohack.doseRead.window", ["dbPath": dbPath])
        XCTAssertNotNil(winBad["error"])
    }

    func testThousandDraftSentencePropertyTest() async throws {
        let dir = try CoreV3TestSupport.makeScratchDir("core_v3_1000")
        defer { try? FileManager.default.removeItem(at: dir) }
        let dbPath = dir.appendingPathComponent("goose_biohack.sqlite").path
        let nowMs: Int64 = 1_797_705_000_000
        let zone = PkZone.fixed(offsetSec: 0)
        defer { Task { await CoreV3TestSupport.release(dbPath: dbPath) } }
        _ = try await CoreV3TestSupport.call(CoreV4OpName.biohackEnsureSchema, [
            "dbPath": dbPath, "zone": CoreV3TestSupport.utcZone, "nowEpochSec": nowMs / 1_000,
        ])

        for i in 0..<1_000 {
            // A person types 0.075. The sum of the two would be 0.07500000000000001.
            let amount = Double(25 + i * 10) / 1_000
            let isSc = i % 2 == 0
            let hasSite = isSc && (i % 3 == 0)
            let isUnknown = i % 17 == 0
            let site: IntakeSiteDecision = hasSite ? .confirmed(.leftQuad, source: .userPicked) : .notRecorded
            let draft = PendingDoseDraft(
                requestId: "prop_\(i)",
                compoundId: isSc ? "semaglutide_sc" : "caffeine",
                compoundName: isSc ? "Semaglutide" : "Caffeine",
                amount: isUnknown ? .unrecorded : .known(value: amount, unit: .mg),
                route: isSc ? .subcutaneous : .oral,
                formulation: .immediateRelease,
                site: site,
                lot: .notRecorded,
                when: i % 5 == 0 ? .at(epochSec: nowMs / 1_000 - Int64(i * 60)) : .now,
                zoneId: "UTC"
            )
            guard case .success(let commit) = PendingDoseCommit.make(draft, lots: [], nowMs: nowMs, zone: zone) else {
                XCTFail("Draft \(i) unexpectedly blocked")
                return
            }
            let sentence = commit.sentence()
            if isUnknown {
                XCTAssertTrue(sentence.contains("\(draft.compoundName), amount not recorded"), "Unknown draft must say not recorded: \(sentence)")
            } else {
                let amountStr = PendingDoseCommit.formatUnroundedAmount(amount)
                XCTAssertTrue(sentence.contains(amountStr), "Sentence must contain unrounded amount \(amountStr): \(sentence)")
            }
            XCTAssertNil(commit.draw, "Must never synthesize draw without lot concentration")
            if isSc && !hasSite {
                XCTAssertTrue(sentence.contains("site not recorded"), "Unsited SC must say site not recorded: \(sentence)")
            }
            let ev = try commit.event(tapMs: nowMs)
            if !isUnknown {
                XCTAssertEqual(ev.doseAmount, amount)
            } else {
                XCTAssertTrue(ev.doseUnknown)
            }
            XCTAssertEqual(ev.injectionSite, hasSite ? .leftQuad : nil)
            XCTAssertEqual(ev.injectionSiteSource, hasSite ? "userPicked" : nil)

            // Commit AND read back ALL 1,000 drafts through `goose.doseCommitPreview` + `biohack.commitDose`
            // covering oral & SC, sited & unsited, known & unrecorded amounts, `.now` & explicit times.
            let draftJson: [String: Any] = [
                "requestId": draft.requestId,
                "compoundId": draft.compoundId,
                "compoundName": draft.compoundName,
                "amount": isUnknown ? ["unrecorded": [:]] : ["known": ["value": amount, "unit": "mg"]],
                "route": draft.route.rawValue,
                "formulation": draft.formulation.rawValue,
                "fedState": draft.fedState.rawValue,
                "site": hasSite ? ["confirmed": ["siteCode": "LEFT_QUAD", "source": "userPicked"]] : ["notRecorded": [:]],
                "lot": ["notRecorded": [:]],
                "when": (i % 5 == 0) ? ["at": ["epochSec": nowMs / 1_000 - Int64(i * 60)]] : ["now": [:]],
                "note": "",
                "zoneId": "UTC",
            ]
            let prev = try await CoreV3TestSupport.call(CoreV4OpName.gooseDoseCommitPreview, [
                "draft": draftJson, "lots": [], "nowMs": nowMs,
            ])
            let prevHash = try XCTUnwrap(prev["draftHash"] as? String)
            XCTAssertEqual(prevHash, commit.draftHash)
            let committed = try await CoreV3TestSupport.call(CoreV4OpName.biohackCommitDose, [
                "dbPath": dbPath, "zone": CoreV3TestSupport.utcZone,
                "draft": draftJson, "draftHash": prevHash, "tapEpochMs": nowMs,
            ])
            XCTAssertEqual(committed["status"] as? String, "COMMITTED", "Draft \(i) failed commit: \(committed)")
            XCTAssertEqual(committed["sentence"] as? String, sentence)
            let doseId = try XCTUnwrap(committed["doseId"] as? String)
            let readBack = try await CoreV3TestSupport.call("biohack.doseRead", [
                "dbPath": dbPath, "zone": CoreV3TestSupport.utcZone, "nowEpochSec": nowMs / 1_000,
                "op": "getDoseById", "id": doseId,
            ])
            let saved = try BiohackJsonCodec.decodeDose(try XCTUnwrap(readBack["payloadJson"] as? String))
            XCTAssertEqual(saved.compoundId, draft.compoundId)
            XCTAssertEqual(saved.route, draft.route)
            XCTAssertEqual(saved.injectionSite, hasSite ? .leftQuad : nil)
            XCTAssertEqual(saved.injectionSiteSource, hasSite ? "userPicked" : nil)
            XCTAssertEqual(saved.doseUnknown, isUnknown)
            if !isUnknown {
                XCTAssertEqual(saved.doseAmount, amount, accuracy: 1e-9)
            }
        }
    }

    func testP110ConfirmStackProvenanceAndDecisions() async throws {
        let dir = try CoreV3TestSupport.makeScratchDir("core_v3_p110")
        defer { try? FileManager.default.removeItem(at: dir) }
        let dbPath = dir.appendingPathComponent("goose_biohack.sqlite").path
        // 2026-12-20 08:30:00 UTC
        let nowSec: Int64 = 1_797_755_400
        let nowMs = nowSec * 1_000
        defer { Task { await CoreV3TestSupport.release(dbPath: dbPath) } }

        _ = try await CoreV3TestSupport.call(CoreV4OpName.biohackEnsureSchema, [
            "dbPath": dbPath, "zone": CoreV3TestSupport.utcZone, "nowEpochSec": nowSec,
        ])

        // 2. confirmScheduledStack with injectionSite and NO injectionSiteSource MUST store nil.
        let cs = try await CoreV3TestSupport.call("biohack.confirmScheduledStack", [
            "dbPath": dbPath, "zone": CoreV3TestSupport.utcZone,
            "commitUtcMs": nowMs, "stackCaptureId": "sc_cs_p110",
            "items": [[
                "scheduleId": "sch_cs_p110", "slotKey": "sched:sch_cs_p110:2026-12-20",
                "doseId": "d_cs_p110", "compoundId": "bpc_157",
                "doseAmount": 0.25, "doseUnit": "MG", "route": "SUBCUTANEOUS",
                "injectionSite": "RIGHT_QUAD", "takenAtEpochSec": nowSec,
            ]],
        ])
        XCTAssertEqual(cs["status"] as? String, "COMMITTED")
        let csRead = try await CoreV3TestSupport.call("biohack.doseRead", [
            "dbPath": dbPath, "zone": CoreV3TestSupport.utcZone, "nowEpochSec": nowSec,
            "op": "getDoseById", "id": "d_cs_p110",
        ])
        let csDecoded = try BiohackJsonCodec.decodeDose(try XCTUnwrap(csRead["payloadJson"] as? String))
        XCTAssertEqual(csDecoded.injectionSite, .rightQuad)
        XCTAssertNil(csDecoded.injectionSiteSource, "P1-10: confirmScheduledStack must not stamp missing source as userPicked")

        // 3. takeDue accepts explicit `siteDecisions: .acceptedSuggestion` and `lotDecisions: .confirmed`.
        let lot = try InventoryLot(
            id: "lot_p110", compoundId: "tirzepatide_sc", label: "Tirzepatide vial", mode: .vialReconstitution,
            initialAmount: 5.0, remainingAmount: 5.0, lowThreshold: 1.0, unitLabel: "mg",
            vialMg: 5.0, diluentMl: 2.0, isActiveDraw: true, updatedAtEpochSec: nowSec)
        _ = try await CoreV3TestSupport.call("biohack.supplyWrite", [
            "dbPath": dbPath, "zone": CoreV3TestSupport.utcZone, "nowEpochSec": nowSec,
            "op": "saveInventoryLot", "payloadJson": try BiohackJsonCodec.encodeInventoryLot(lot),
        ])
        let sched = try DoseSchedule(
            id: "sch_grp_p110", compoundId: "tirzepatide_sc", startEpochSec: nowSec - 86_400,
            steps: [TitrationStep(stepIndex: 0, doseQuantity: DoseQuantity(0.25, .mg), intervalHours: 24, durationDays: 14)],
            route: .subcutaneous, formulation: .immediateRelease)
        _ = try await CoreV3TestSupport.call("biohack.scheduleWrite", [
            "dbPath": dbPath, "zone": CoreV3TestSupport.utcZone, "nowEpochSec": nowSec,
            "op": "upsertSchedule", "payloadJson": try BiohackJsonCodec.encodeSchedule(sched),
        ])
        let due = try await CoreV3TestSupport.call("biohack.dueGroups", [
            "dbPath": dbPath, "zone": CoreV3TestSupport.utcZone, "nowEpochSec": nowSec,
        ])
        let card = try XCTUnwrap(CoreV3TestSupport.shown(due).first { ($0["slotKey"] as? String)?.hasPrefix("sched:sch_grp_p110:") == true })

        // §5.2: Shared explicit `siteCode` wire spelling (NOT synthesized `"_0"`) matching `commitDose`.
        let siteDecObj: [String: Any] = [
            "sch_grp_p110": ["confirmed": ["siteCode": "ABDOMEN_LR", "source": "acceptedSuggestion"]],
        ]
        let lotDecObj: [String: Any] = [
            "sch_grp_p110": ["confirmed": ["lotId": "lot_p110", "presetId": NSNull(), "source": "userPicked"]],
        ]

        let confirmed = try await CoreV3TestSupport.call("biohack.takeDue", [
            "dbPath": dbPath, "zone": CoreV3TestSupport.utcZone,
            "slotKeys": [try XCTUnwrap(card["slotKey"] as? String)], "shown": [card], "nowMs": nowMs,
            "siteDecisions": siteDecObj, "lotDecisions": lotDecObj,
        ])
        XCTAssertEqual(confirmed["status"] as? String, "COMMITTED")
        let receipt = try XCTUnwrap(confirmed["receipt"] as? [String: Any])
        let itemReceipts = try XCTUnwrap(receipt["itemReceipts"] as? [[String: Any]])
        let grpDoseId = try XCTUnwrap(itemReceipts.first?["doseId"] as? String)
        let grpRead = try await CoreV3TestSupport.call("biohack.doseRead", [
            "dbPath": dbPath, "zone": CoreV3TestSupport.utcZone, "nowEpochSec": nowSec,
            "op": "getDoseById", "id": grpDoseId,
        ])
        let grpDecoded = try BiohackJsonCodec.decodeDose(try XCTUnwrap(grpRead["payloadJson"] as? String))
        XCTAssertEqual(grpDecoded.injectionSite, .abdomenLR)
        XCTAssertEqual(grpDecoded.injectionSiteSource, InjectionSiteProvenance.acceptedSuggestion.rawValue)
        XCTAssertEqual(grpDecoded.lotId, "lot_p110")

        // Verify lot was debited by 0.25 mg since lot decision was explicitly `.confirmed`.
        let lotRead = try await CoreV3TestSupport.call("biohack.supplyRead", [
            "dbPath": dbPath, "zone": CoreV3TestSupport.utcZone, "nowEpochSec": nowSec,
            "op": "getInventoryLot", "id": "lot_p110",
        ])
        let updatedLot = try BiohackJsonCodec.decodeInventoryLot(try XCTUnwrap(lotRead["payloadJson"] as? String))
        XCTAssertEqual(updatedLot.remainingAmount, 4.75, accuracy: 0.001)
    }

    /// DOSES-069, DOSES-071, DOSES-104: the due list names the vial, taking the slot draws it, and one Undo gives it back.
    func testDueSlotNamesItsVialAndTakeDueDrawsItUntilUndone() async throws {
        let dir = try CoreV3TestSupport.makeScratchDir("core_v3_take_due")
        defer { try? FileManager.default.removeItem(at: dir) }
        let dbPath = dir.appendingPathComponent("goose_biohack.sqlite").path
        let nowSec: Int64 = 1_797_755_400  // 2026-12-20 08:30 UTC
        let nowMs = nowSec * 1_000
        defer { Task { await CoreV3TestSupport.release(dbPath: dbPath) } }
        let base: [String: Any] = ["dbPath": dbPath, "zone": CoreV3TestSupport.utcZone, "nowEpochSec": nowSec]
        func call(_ op: String, _ extra: [String: Any]) async throws -> [String: Any] {
            try await CoreV3TestSupport.call(op, base.merging(extra) { $1 })
        }
        _ = try await call(CoreV4OpName.biohackEnsureSchema, [:])

        let lot = try InventoryLot(
            id: "lot_due", compoundId: "tirzepatide_sc", label: "Tirz vial", mode: .vialReconstitution,
            initialAmount: 10.0, remainingAmount: 10.0, lowThreshold: 1.0, unitLabel: "mg",
            vialMg: 10.0, diluentMl: 2.0, isActiveDraw: true, updatedAtEpochSec: nowSec)
        _ = try await call("biohack.supplyWrite", ["op": "saveInventoryLot", "payloadJson": try BiohackJsonCodec.encodeInventoryLot(lot)])
        for (id, compound, route, hour) in [("inj", "tirzepatide_sc", Route.subcutaneous, 8), ("night", "melatonin_ir", Route.oral, 22)] {
            let sched = try DoseSchedule(
                id: id, compoundId: compound, startEpochSec: nowSec - 3 * 86_400,
                steps: [TitrationStep(stepIndex: 0, doseQuantity: DoseQuantity(2.5, .mg), intervalHours: 24, durationDays: 90,
                                      targetLocalMin: hour * 60)],
                route: route)
            _ = try await call("biohack.scheduleWrite", ["op": "upsertSchedule", "payloadJson": try BiohackJsonCodec.encodeSchedule(sched)])
        }

        let due = try await call("biohack.dueGroups", [:])
        let slots = try XCTUnwrap(due["slots"] as? [[String: Any]])
        XCTAssertEqual(slots.compactMap { $0["phase"] as? String }, ["OVERDUE", "COMING_UP"])
        let injection = try XCTUnwrap(slots.first)
        let drawLot = try XCTUnwrap(injection["drawLot"] as? [String: Any])
        XCTAssertEqual(drawLot["lotId"] as? String, "lot_due")
        XCTAssertEqual(try XCTUnwrap(drawLot["u100Units"] as? Double), 50.0, accuracy: 1e-9)  // 2.5 mg at 5 mg/mL is 0.5 mL
        XCTAssertNil(slots.last?["drawLot"])

        // The Log dose sheet gets the same answer.
        let sheet = try await call("biohack.usableLots", [
            "compoundId": "tirzepatide_sc", "amount": 2.5, "unit": "MG", "route": "SUBCUTANEOUS",
        ])
        XCTAssertEqual((sheet["drawLot"] as? [String: Any])?["lotId"] as? String, "lot_due")

        let taken = try await call("biohack.takeDue", [
            "slotKeys": [try XCTUnwrap(injection["slotKey"] as? String)], "shown": CoreV3TestSupport.shown(due), "nowMs": nowMs,
            "lotDecisions": ["inj": ["confirmed": ["lotId": "lot_due", "source": "acceptedSuggestion"]]],
        ])
        XCTAssertEqual(taken["status"] as? String, "COMMITTED")
        let receipt = try XCTUnwrap(taken["receipt"] as? [String: Any])
        XCTAssertEqual((receipt["itemReceipts"] as? [[String: Any]])?.count, 1)
        func left() async throws -> Double {
            let read = try await call("biohack.supplyRead", ["op": "getInventoryLot", "id": "lot_due"])
            return try BiohackJsonCodec.decodeInventoryLot(try XCTUnwrap(read["payloadJson"] as? String)).remainingAmount
        }
        let afterTake = try await left()
        XCTAssertEqual(afterTake, 7.5, accuracy: 1e-9)

        let undone = try await call("biohack.undoStackBatch", [
            "stackCaptureId": try XCTUnwrap(receipt["stackCaptureId"] as? String), "nowMs": nowMs + 1_000,
        ])
        XCTAssertEqual(undone["status"] as? String, "UNDONE")
        let afterUndo = try await left()
        XCTAssertEqual(afterUndo, 10.0, accuracy: 1e-9)
    }

    /// 2.5 mg by hand at 08:00 and 5 mg due at 09:00: one open slot, and the dose by hand beside it in every answer.
    func testWhatWasLoggedByHandIsBesideTheOpenSlotInEveryAnswer() async throws {
        let dir = try CoreV3TestSupport.makeScratchDir("core_v3_logged_by_hand")
        defer { try? FileManager.default.removeItem(at: dir) }
        let dbPath = dir.appendingPathComponent("goose_biohack.sqlite").path
        let eight: Int64 = 1_797_753_600, nowSec = eight + 7_200  // 2026-12-20 08:00 and 10:00 UTC
        defer { Task { await CoreV3TestSupport.release(dbPath: dbPath) } }
        let base: [String: Any] = ["dbPath": dbPath, "zone": CoreV3TestSupport.utcZone, "nowEpochSec": nowSec]
        func call(_ op: String, _ extra: [String: Any]) async throws -> [String: Any] {
            try await CoreV3TestSupport.call(op, base.merging(extra) { $1 })
        }
        _ = try await call(CoreV4OpName.biohackEnsureSchema, [:])
        let sched = try DoseSchedule(
            id: "inj", compoundId: "tirzepatide_sc", startEpochSec: eight + 3_600,
            steps: [TitrationStep(stepIndex: 0, doseQuantity: DoseQuantity(5, .mg), intervalHours: 24, durationDays: 90)], route: .subcutaneous)
        _ = try await call("biohack.scheduleWrite", ["op": "upsertSchedule", "payloadJson": try BiohackJsonCodec.encodeSchedule(sched)])
        let dose = try DoseEvent("hand", "tirzepatide_sc", "Tirzepatide", 2.5, eight, 120, doseAmount: 2.5, doseUnit: .mg, route: .subcutaneous,
                                 utcOffsetSeconds: 0)
        _ = try await call("biohack.doseWrite", ["op": "logDose", "payloadJson": try BiohackJsonCodec.encodeDose(dose)])

        let days = ["fromDayIso": "2026-12-20", "toDayIso": "2026-12-20"]
        let answers = [
            ("biohack.dueGroups", try await call("biohack.dueGroups", [:])["slots"]),
            ("biohack.daySlots", try await call("biohack.daySlots", days)["slots"]),
            ("biohack.adherenceCalendar", try await call("biohack.adherenceCalendar", days)["days"]),
        ]
        for (op, answer) in answers {
            let rows = try XCTUnwrap(answer as? [[String: Any]], op)
            XCTAssertEqual(rows.count, 1, op)
            let byHand = try XCTUnwrap(rows.first?["loggedByHand"] as? [[String: Any]], op)
            XCTAssertEqual(byHand.count, 1, op)
            XCTAssertEqual(byHand.first?["doseId"] as? String, "hand", op)
            XCTAssertEqual(byHand.first?["takenAtSec"] as? Int64, eight, op)
            XCTAssertEqual(byHand.first?["amount"] as? Double, 2.5, op)
            XCTAssertEqual(byHand.first?["unit"] as? String, "MG", op)
        }

        // Before the save: 5 mg typed now is the due dose, and another 2.5 mg leaves it due.
        for (amount, place) in [(5.0, 1), (2.5, nil)] as [(Double, Int?)] {
            func draft(_ id: String, _ compound: String, _ amount: Double) -> [String: Any] {
                ["requestId": id, "compoundId": compound, "compoundName": compound, "amount": ["known": ["value": amount, "unit": "MG"]],
                 "route": "SUBCUTANEOUS", "formulation": "IMMEDIATE_RELEASE", "fedState": "AUTO", "site": ["notRecorded": [:]],
                 "lot": ["notRecorded": [:]], "when": ["now": [:]], "note": "", "zoneId": "UTC"]
            }
            let drafts = [draft("other", "bpc_157", 0.25), draft("typed", "tirzepatide_sc", amount)]
            let response = try await call("biohack.slotsFilledBy", ["drafts": drafts])
            let slots = try XCTUnwrap(response["slots"] as? [[String: Any]])
            XCTAssertEqual(slots.map { $0["slotKey"] as? String }, ["sched:inj:2026-12-20"])
            XCTAssertEqual(slots.first?["dueAtEpochSec"] as? Int64, eight + 3_600)
            XCTAssertEqual(slots.first?["amount"] as? Double, 5)
            XCTAssertEqual(slots.first?["filledBy"] as? Int, place)
        }
    }

    /// PROGRAMS-009: Android's program record has no field for how a step ends. A titration it saves waits for its doses, and
    /// `biohack.dueGroups` says which step each schedule is in and how many doses move it on.
    func testATitrationSavedWithoutAStepRuleStaysOnItsStepUntilItsDosesAreLogged() async throws {
        let dir = try CoreV3TestSupport.makeScratchDir("core_v3_titration_step")
        defer { try? FileManager.default.removeItem(at: dir) }
        let dbPath = dir.appendingPathComponent("goose_biohack.sqlite").path
        let nowSec: Int64 = 1_797_755_400  // 2026-12-20 08:30 UTC
        defer { Task { await CoreV3TestSupport.release(dbPath: dbPath) } }
        let base: [String: Any] = ["dbPath": dbPath, "zone": CoreV3TestSupport.utcZone, "nowEpochSec": nowSec]
        func call(_ op: String, _ extra: [String: Any]) async throws -> [String: Any] {
            try await CoreV3TestSupport.call(op, base.merging(extra) { $1 })
        }
        _ = try await call(CoreV4OpName.biohackEnsureSchema, [:])
        // Started 40 days ago with 7 days to a step, and nothing logged: by date it would long be on 5 mg.
        let titration = try DoseSchedule(
            id: "glp", compoundId: "tirzepatide_sc", startEpochSec: nowSec - 40 * 86_400,
            steps: [2.5, 5].enumerated().map {
                TitrationStep(stepIndex: $0.offset, doseQuantity: DoseQuantity($0.element, .mg), intervalHours: 24, durationDays: 7)
            },
            route: .subcutaneous)
        let payload = try BiohackJsonCodec.encodeSchedule(titration)
        XCTAssertFalse(payload.contains("stepAdvanceMode"))
        _ = try await call("biohack.scheduleWrite", ["op": "upsertSchedule", "payloadJson": payload])

        let due = try await call("biohack.dueGroups", [:])
        let group = try XCTUnwrap((due["dueGroups"] as? [[String: Any]])?.first)
        let item = try XCTUnwrap((group["items"] as? [[String: Any]])?.first)
        XCTAssertEqual(item["amount"] as? Double, 2.5)
        let state = try XCTUnwrap((due["scheduleStates"] as? [[String: Any]])?.first)
        XCTAssertEqual(state["scheduleId"] as? String, "glp")
        XCTAssertEqual(state["stepNumber"] as? Int, 1)
        XCTAssertEqual(state["stepCount"] as? Int, 2)
        XCTAssertEqual(state["dosesLogged"] as? Int, 0)
        XCTAssertEqual(state["dosesNeeded"] as? Int, 7)
    }

    /// A titration counts its doses by the step each was offered at. The last weekly dose of step 1 was due last night, and today
    /// is the first day of step 2, so the step of today is not the step of that dose.
    func testADueSlotSaysWhichStepItsDoseIsOf() async throws {
        let dir = try CoreV3TestSupport.makeScratchDir("core_v3_slot_step")
        defer { try? FileManager.default.removeItem(at: dir) }
        let dbPath = dir.appendingPathComponent("goose_biohack.sqlite").path
        let nowSec: Int64 = 1_797_755_400  // 2026-12-20 08:30 UTC
        defer { Task { await CoreV3TestSupport.release(dbPath: dbPath) } }
        let base: [String: Any] = ["dbPath": dbPath, "zone": CoreV3TestSupport.utcZone, "nowEpochSec": nowSec]
        func call(_ op: String, _ extra: [String: Any]) async throws -> [String: Any] {
            try await CoreV3TestSupport.call(op, base.merging(extra) { $1 })
        }
        _ = try await call(CoreV4OpName.biohackEnsureSchema, [:])
        // Saturdays at 20:00 from 12 December. Step 1 covers eight days, so it ends with 19 December.
        let titration = try DoseSchedule(
            id: "glp", compoundId: "tirzepatide_sc", startEpochSec: nowSec - 8 * 86_400 + 41_400,
            steps: [2.5, 5].enumerated().map {
                TitrationStep(stepIndex: $0.offset, doseQuantity: DoseQuantity($0.element, .mg), intervalHours: 168, durationDays: 8)
            },
            route: .subcutaneous)
        var payload = try XCTUnwrap(try JSONSerialization.jsonObject(with: Data(BiohackJsonCodec.encodeSchedule(titration).utf8)) as? [String: Any])
        payload["stepAdvanceMode"] = "CALENDAR"
        let json = String(decoding: try JSONSerialization.data(withJSONObject: payload), as: UTF8.self)
        _ = try await call("biohack.scheduleWrite", ["op": "upsertSchedule", "payloadJson": json])

        let due = try await call("biohack.dueGroups", [:])
        let slot = try XCTUnwrap((due["slots"] as? [[String: Any]])?.first)
        XCTAssertEqual(slot["slotKey"] as? String, "sched:glp:2026-12-19")
        XCTAssertEqual(slot["stepIndex"] as? Int, 0)
        XCTAssertEqual((due["scheduleStates"] as? [[String: Any]])?.first?["stepIndex"] as? Int, 1)
        let past = try await call("biohack.daySlots", ["fromDayIso": "2026-12-19", "toDayIso": "2026-12-26"])
        XCTAssertEqual((past["slots"] as? [[String: Any]])?.map { $0["stepIndex"] as? Int }, [0, 1])
    }

    /// DOSES-098, DOSES-037: a stack saves whole with one receipt, a retry stores nothing more, and a bad dose stops all of it.
    func testDoseStackSavesWholeReplaysAndNamesTheDoseThatStoppedIt() async throws {
        let dir = try CoreV3TestSupport.makeScratchDir("core_v3_dose_stack")
        defer { try? FileManager.default.removeItem(at: dir) }
        let dbPath = dir.appendingPathComponent("goose_biohack.sqlite").path
        let nowMs: Int64 = 1_797_755_400_000
        defer { Task { await CoreV3TestSupport.release(dbPath: dbPath) } }
        let base: [String: Any] = ["dbPath": dbPath, "zone": CoreV3TestSupport.utcZone, "nowEpochSec": nowMs / 1_000]
        _ = try await CoreV3TestSupport.call(CoreV4OpName.biohackEnsureSchema, base)

        func item(_ id: String, _ compound: String, _ amount: Double) async throws -> [String: Any] {
            let draft: [String: Any] = [
                "requestId": id, "compoundId": compound, "compoundName": compound,
                "amount": ["known": ["value": amount, "unit": "mg"]],
                "route": "ORAL", "formulation": "IMMEDIATE_RELEASE", "fedState": "AUTO",
                "site": ["notRecorded": [:]], "lot": ["notRecorded": [:]], "when": ["now": [:]],
                "note": "", "zoneId": "UTC",
            ]
            let preview = try await CoreV3TestSupport.call(CoreV4OpName.gooseDoseCommitPreview, ["draft": draft, "lots": [], "nowMs": nowMs])
            return ["draft": draft, "draftHash": try XCTUnwrap(preview["draftHash"] as? String)]
        }
        func save(_ requestId: String, _ items: [[String: Any]], at tapMs: Int64) async throws -> [String: Any] {
            try await CoreV3TestSupport.call("biohack.commitDoseStack", base.merging([
                "requestId": requestId, "items": items, "tapEpochMs": tapMs,
            ]) { $1 })
        }
        func doseCount() async throws -> Int? {
            try await CoreV3TestSupport.call("biohack.listAllDoses", base)["totalCount"] as? Int
        }

        let good = [try await item("m1", "caffeine", 100), try await item("m2", "l_theanine", 200)]
        let saved = try await save("stack_1", good, at: nowMs)
        XCTAssertEqual(saved["status"] as? String, "COMMITTED")
        XCTAssertEqual(saved["doseIds"] as? [String], ["dose:m1", "dose:m2"])
        XCTAssertEqual((saved["sentences"] as? [String])?.count, 2)
        let retried = try await save("stack_1", good, at: nowMs + 4_000)
        XCTAssertEqual(retried["status"] as? String, "REPLAYED")
        let afterRetry = try await doseCount()
        XCTAssertEqual(afterRetry, 2)

        // The second dose has no amount: nothing is stored, and the answer names it.
        let refused = try await save("stack_2", [try await item("m3", "caffeine", 50), try await item("m4", "l_theanine", 0)], at: nowMs)
        let reason = try XCTUnwrap(refused["error"] as? String)
        XCTAssertTrue(reason.contains("L-Theanine") && reason.contains("amountNotPositive"), reason)
        let afterRefusal = try await doseCount()
        XCTAssertEqual(afterRefusal, 2)

        // What a tray holds besides: a named group, an amount in the user's own words, and an id of the form's own.
        let tea = try await item("m5", "l_theanine", 200)
        var words = try XCTUnwrap(tea["draft"] as? [String: Any])
        words["amount"] = ["unrecorded": [:]]
        let wordsPreview = try await CoreV3TestSupport.call(CoreV4OpName.gooseDoseCommitPreview, ["draft": words, "lots": [], "nowMs": nowMs])
        let wordsHash = try XCTUnwrap(wordsPreview["draftHash"] as? String)
        let said: [String: Any] = ["draft": words, "draftHash": wordsHash, "doseId": "checkin_tea", "journalQuantity": ["amount": "2", "unit": "cups"]]
        let grouped = try await item("m6", "caffeine", 50).merging(["group": ["name": "Focus", "signature": "caffeine:50"]]) { $1 }
        let tray = try await save("stack_3", [said, grouped], at: nowMs)
        XCTAssertEqual(tray["status"] as? String, "COMMITTED", "\(tray)")
        XCTAssertEqual(tray["doseIds"] as? [String], ["checkin_tea", "dose:m6"])
        XCTAssertEqual((tray["sentences"] as? [String])?.first?.hasPrefix("2 cups"), true, "\(tray)")
        XCTAssertNil(tray["keptDoseIds"])
        let half = [said, try await item("m7", "caffeine", 25)]
        let later = try await save("stack_4", half, at: nowMs)
        XCTAssertEqual(later["doseIds"] as? [String], ["dose:m7"])
        XCTAssertEqual(later["keptDoseIds"] as? [String], ["checkin_tea"])
        // The same save again says the same: what it stored, and what it left alone.
        let laterAgain = try await save("stack_4", half, at: nowMs + 2_000)
        XCTAssertEqual(laterAgain["status"] as? String, "REPLAYED")
        XCTAssertEqual(laterAgain["doseIds"] as? [String], ["dose:m7"])
        XCTAssertEqual(laterAgain["keptDoseIds"] as? [String], ["checkin_tea"])
        let trayAgain = try await save("stack_3", [said, grouped], at: nowMs + 2_000)
        XCTAssertEqual(trayAgain["status"] as? String, "REPLAYED")
        XCTAssertNil(trayAgain["keptDoseIds"])
        // The same request with another group is another save, and is refused.
        let changed = try await save("stack_3", [said, try await item("m6", "caffeine", 50)], at: nowMs)
        XCTAssertTrue((changed["error"] as? String)?.contains("draftHashMismatch") == true, "\(changed)")
        for stack in ["stackcap:stack_3", "stackcap:stack_4"] {
            _ = try await CoreV3TestSupport.call("biohack.undoStackBatch", base.merging(["stackCaptureId": stack, "nowMs": nowMs + 9_000]) { $1 })
        }
        // Also after its Undo.
        let taken = try await save("stack_4", half, at: nowMs + 9_500)
        XCTAssertEqual(taken["status"] as? String, "UNDONE")
        XCTAssertEqual(taken["keptDoseIds"] as? [String], ["checkin_tea"])

        let receipt = try XCTUnwrap(saved["receipt"] as? [String: Any])
        let undone = try await CoreV3TestSupport.call("biohack.undoStackBatch", base.merging([
            "stackCaptureId": try XCTUnwrap(receipt["stackCaptureId"] as? String), "nowMs": nowMs + 10_000,
        ]) { $1 })
        XCTAssertEqual(undone["status"] as? String, "UNDONE")
        XCTAssertEqual(undone["removedCount"] as? Int, 2)
        let afterUndo = try await doseCount()
        XCTAssertEqual(afterUndo, 0)
    }

    /// K006: a schedule in no program is due too. Its slot has no program id, and the form's call says so with "".
    func testADueDoseOfAScheduleWithNoProgramIsSavedByBothCalls() async throws {
        let dir = try CoreV3TestSupport.makeScratchDir("core_v3_no_program")
        defer { try? FileManager.default.removeItem(at: dir) }
        let dbPath = dir.appendingPathComponent("goose_biohack.sqlite").path
        let nowSec: Int64 = 1_797_755_400  // 2026-12-20 08:30 UTC
        let nowMs = nowSec * 1_000
        defer { Task { await CoreV3TestSupport.release(dbPath: dbPath) } }
        let base: [String: Any] = ["dbPath": dbPath, "zone": CoreV3TestSupport.utcZone, "nowEpochSec": nowSec]
        _ = try await CoreV3TestSupport.call(CoreV4OpName.biohackEnsureSchema, base)
        for (id, compound) in [("coffee", "caffeine"), ("sleep", "melatonin_ir")] {
            let schedule = try DoseSchedule(
                id: id, compoundId: compound, startEpochSec: nowSec - 3 * 86_400,
                steps: [TitrationStep(stepIndex: 0, doseQuantity: DoseQuantity(5, .mg), intervalHours: 24, durationDays: 90, targetLocalMin: 480)],
                route: .oral)
            let write: [String: Any] = ["op": "upsertSchedule", "payloadJson": try BiohackJsonCodec.encodeSchedule(schedule)]
            _ = try await CoreV3TestSupport.call("biohack.scheduleWrite", base.merging(write) { $1 })
        }
        let due = try await CoreV3TestSupport.call("biohack.dueGroups", base)
        let slots = try XCTUnwrap(due["slots"] as? [[String: Any]])
        XCTAssertEqual(slots.count, 2)

        var items: [[String: Any]] = []
        for slot in slots {
            let id = try XCTUnwrap(slot["scheduleId"] as? String), key = try XCTUnwrap(slot["slotKey"] as? String)
            let draft: [String: Any] = [
                "requestId": "form_\(id)", "compoundId": id == "coffee" ? "caffeine" : "melatonin_ir", "compoundName": id,
                "amount": ["known": ["value": 5.0, "unit": "mg"]],
                "route": "ORAL", "formulation": "IMMEDIATE_RELEASE", "fedState": "AUTO",
                "site": ["notRecorded": [:]], "lot": ["notRecorded": [:]], "when": ["now": [:]],
                "slot": ["scheduleId": id, "slotKey": key, "programId": "", "scheduleStepIndex": 0],
                "note": "", "zoneId": "UTC",
            ]
            let preview = try await CoreV3TestSupport.call(CoreV4OpName.gooseDoseCommitPreview, ["draft": draft, "lots": [], "nowMs": nowMs])
            items.append(["draft": draft, "draftHash": try XCTUnwrap(preview["draftHash"] as? String)])
        }
        let alone = try await CoreV3TestSupport.call(CoreV4OpName.biohackCommitDose, base.merging(items[0]) { $1 }.merging(["tapEpochMs": nowMs]) { $1 })
        XCTAssertEqual(alone["status"] as? String, "COMMITTED", "\(alone)")
        let stack: [String: Any] = ["requestId": "tray", "items": [items[1]], "tapEpochMs": nowMs]
        let tray = try await CoreV3TestSupport.call("biohack.commitDoseStack", base.merging(stack) { $1 })
        XCTAssertEqual(tray["status"] as? String, "COMMITTED", "\(tray)")

        let after = try await CoreV3TestSupport.call("biohack.dueGroups", base)
        XCTAssertEqual(after["dueCount"] as? Int, 0, "\(after)")
    }

    func testR3CompoundChangeDropsStaleFieldsAndRetryBeforeBlockerAndAlreadyLoggedIdAndDeletedLotMove() async throws {
        let dir = try CoreV3TestSupport.makeScratchDir("core_v3_r3")
        defer { try? FileManager.default.removeItem(at: dir) }
        let dbPath = dir.appendingPathComponent("goose_biohack.sqlite").path
        let nowSec: Int64 = 1_797_755_400
        let nowMs = nowSec * 1_000
        defer { Task { await CoreV3TestSupport.release(dbPath: dbPath) } }

        _ = try await CoreV3TestSupport.call(CoreV4OpName.biohackEnsureSchema, [
            "dbPath": dbPath, "zone": CoreV3TestSupport.utcZone, "nowEpochSec": nowSec,
        ])

        // 1. P1-4 Core: changing `compoundId` on updateDose drops overrideHalfLifeHours, lotId, presetId, injectionSiteSource
        //    even when Android's encoder omits those keys.
        let lotBpc = try InventoryLot(
            id: "lot_bpc_r3", compoundId: "bpc_157", label: "bpc", mode: .vialReconstitution,
            initialAmount: 5.0, remainingAmount: 5.0, lowThreshold: 1.0, unitLabel: "mg",
            vialMg: 5.0, diluentMl: 2.0, isActiveDraw: true, updatedAtEpochSec: nowSec)
        _ = try await CoreV3TestSupport.call("biohack.supplyWrite", [
            "dbPath": dbPath, "zone": CoreV3TestSupport.utcZone, "nowEpochSec": nowSec,
            "op": "saveInventoryLot", "payloadJson": try BiohackJsonCodec.encodeInventoryLot(lotBpc),
        ])
        let orig = try DoseEvent(
            "d_r3_change", "bpc_157", "BPC-157", 0.25, nowSec, 4.0,
            doseAmount: 0.25, doseUnit: .mg, route: .subcutaneous,
            note: "wrong note", overrideHalfLifeHours: 7.0,
            injectionSite: .abdomenUL, injectionSiteSource: InjectionSiteProvenance.acceptedSuggestion.rawValue,
            lotId: "lot_bpc_r3", presetId: "pre_bpc")
        _ = try await CoreV3TestSupport.call("biohack.doseWrite", [
            "dbPath": dbPath, "zone": CoreV3TestSupport.utcZone, "nowEpochSec": nowSec,
            "op": "logDose", "payloadJson": try BiohackJsonCodec.encodeDose(orig),
        ])
        // Simulate Android BiohackJsonCodec.encodeDose omitting overrideHalfLifeHours, lotId, presetId, injectionSiteSource
        let changedJson = #"{"id":"d_r3_change","compoundId":"l_theanine","compoundName":"L-Theanine","doseMg":200,"takenAtEpochSec":\#(nowSec),"halfLifeHours":1.1,"doseAmount":200,"doseUnit":"MG","route":"ORAL","formulation":"IMMEDIATE_RELEASE","fedState":"AUTO","doseUnknown":false,"note":"","sourceKind":"MANUAL","userModified":false}"#
        _ = try await CoreV3TestSupport.call("biohack.doseWrite", [
            "dbPath": dbPath, "zone": CoreV3TestSupport.utcZone, "nowEpochSec": nowSec,
            "op": "updateDose", "payloadJson": changedJson,
        ])
        let afterChangeRaw = try await CoreV3TestSupport.call("biohack.doseRead", [
            "dbPath": dbPath, "zone": CoreV3TestSupport.utcZone, "nowEpochSec": nowSec,
            "op": "getDoseById", "id": "d_r3_change",
        ])
        let afterChange = try BiohackJsonCodec.decodeDose(try XCTUnwrap(afterChangeRaw["payloadJson"] as? String))
        XCTAssertEqual(afterChange.compoundId, "l_theanine")
        XCTAssertEqual(afterChange.note, "")
        XCTAssertNil(afterChange.overrideHalfLifeHours)
        XCTAssertNil(afterChange.lotId)
        XCTAssertNil(afterChange.presetId)
        XCTAssertNil(afterChange.injectionSiteSource)

        // 2. §5.1: Retry after taking the LAST dose in a vial returns REPLAYED (NOT lotTooSmall).
        let lastLot = try InventoryLot(
            id: "lot_last_r3", compoundId: "tirzepatide_sc", label: "last", mode: .vialReconstitution,
            initialAmount: 0.5, remainingAmount: 0.5, lowThreshold: 0.1, unitLabel: "mg",
            vialMg: 0.5, diluentMl: 1.0, isActiveDraw: true, updatedAtEpochSec: nowSec)
        _ = try await CoreV3TestSupport.call("biohack.supplyWrite", [
            "dbPath": dbPath, "zone": CoreV3TestSupport.utcZone, "nowEpochSec": nowSec,
            "op": "saveInventoryLot", "payloadJson": try BiohackJsonCodec.encodeInventoryLot(lastLot),
        ])
        let lastDraft: [String: Any] = [
            "requestId": "req_last_drop",
            "compoundId": "tirzepatide_sc", "compoundName": "Tirzepatide",
            "amount": ["known": ["value": 0.5, "unit": "mg"]],
            "route": "SUBCUTANEOUS", "formulation": "IMMEDIATE_RELEASE", "fedState": "AUTO",
            "site": ["notRecorded": [:]],
            "lot": ["confirmed": ["lotId": "lot_last_r3", "presetId": NSNull(), "source": "userPicked"]],
            "when": ["now": [:]],
            "note": "", "zoneId": "UTC",
        ]
        let lotsArr = [try XCTUnwrap(try JSONSerialization.jsonObject(with: Data(BiohackJsonCodec.encodeInventoryLot(lastLot).utf8)) as? [String: Any])]
        let lastPrev = try await CoreV3TestSupport.call(CoreV4OpName.gooseDoseCommitPreview, [
            "draft": lastDraft, "lots": lotsArr, "nowMs": nowMs,
        ])
        let lastHash = try XCTUnwrap(lastPrev["draftHash"] as? String)
        let firstLast = try await CoreV3TestSupport.call(CoreV4OpName.biohackCommitDose, [
            "dbPath": dbPath, "zone": CoreV3TestSupport.utcZone,
            "draft": lastDraft, "draftHash": lastHash, "tapEpochMs": nowMs,
        ])
        XCTAssertEqual(firstLast["status"] as? String, "COMMITTED")
        let retryLast = try await CoreV3TestSupport.call(CoreV4OpName.biohackCommitDose, [
            "dbPath": dbPath, "zone": CoreV3TestSupport.utcZone,
            "draft": lastDraft, "draftHash": lastHash, "tapEpochMs": nowMs + 5_000,
        ])
        XCTAssertEqual(retryLast["status"] as? String, "REPLAYED", "§5.1: Retry after draining last vial dose must return REPLAYED, not lotTooSmall")
        let retrySentence = try XCTUnwrap(retryLast["sentence"] as? String)
        XCTAssertTrue(retrySentence.contains("Tirzepatide") && retrySentence.contains("0.5 mg"),
                      "R4 §5.1: REPLAYED retry must return non-empty sentence for saved dose, got '\(retrySentence)'")

        // 3. §5.1 & R4 §5.2: ALREADY_LOGGED returns the EXISTING dose's id AND describes the existing dose (100 mg, NOT rejected 900 mg).
        let slotDraft1: [String: Any] = [
            "requestId": "req_slot_a", "compoundId": "caffeine", "compoundName": "Caffeine",
            "amount": ["known": ["value": 100.0, "unit": "mg"]],
            "route": "ORAL", "formulation": "IMMEDIATE_RELEASE", "fedState": "AUTO",
            "site": ["notRecorded": [:]], "lot": ["notRecorded": [:]], "when": ["now": [:]],
            "slot": ["scheduleId": "sch_dup", "slotKey": "sched:sch_dup:2026-12-20", "programId": "prog_dup", "scheduleStepIndex": 0],
            "note": "", "zoneId": "UTC",
        ]
        var slotDraft2 = slotDraft1
        slotDraft2["requestId"] = "req_slot_b"
        slotDraft2["amount"] = ["known": ["value": 900.0, "unit": "mg"]]
        let p1 = try await CoreV3TestSupport.call(CoreV4OpName.gooseDoseCommitPreview, ["draft": slotDraft1, "lots": [], "nowMs": nowMs])
        let p2 = try await CoreV3TestSupport.call(CoreV4OpName.gooseDoseCommitPreview, ["draft": slotDraft2, "lots": [], "nowMs": nowMs])
        let c1 = try await CoreV3TestSupport.call(CoreV4OpName.biohackCommitDose, [
            "dbPath": dbPath, "zone": CoreV3TestSupport.utcZone,
            "draft": slotDraft1, "draftHash": try XCTUnwrap(p1["draftHash"] as? String), "tapEpochMs": nowMs,
        ])
        let existingId = try XCTUnwrap(c1["doseId"] as? String)
        let c2 = try await CoreV3TestSupport.call(CoreV4OpName.biohackCommitDose, [
            "dbPath": dbPath, "zone": CoreV3TestSupport.utcZone,
            "draft": slotDraft2, "draftHash": try XCTUnwrap(p2["draftHash"] as? String), "tapEpochMs": nowMs,
        ])
        XCTAssertEqual(c2["status"] as? String, "ALREADY_LOGGED")
        XCTAssertEqual(c2["doseId"] as? String, existingId, "§5.1: ALREADY_LOGGED must return existing dose id")
        let dupSentence = try XCTUnwrap(c2["sentence"] as? String)
        XCTAssertTrue(dupSentence.contains("100 mg") && !dupSentence.contains("900"),
                      "R4 §5.2: ALREADY_LOGGED sentence must describe existing 100 mg dose, got '\(dupSentence)'")

        // 4. §5.1: Moving timestamp on a dose whose old lot was deleted succeeds when lotId didn't change.
        let delLotDose = try DoseEvent(
            "d_del_lot", "bpc_157", "BPC-157", 0.25, nowSec - 600, 4.0,
            doseAmount: 0.25, doseUnit: .mg, route: .subcutaneous, lotId: "lot_bpc_r3")
        _ = try await CoreV3TestSupport.call("biohack.doseWrite", [
            "dbPath": dbPath, "zone": CoreV3TestSupport.utcZone, "nowEpochSec": nowSec,
            "op": "logDose", "payloadJson": try BiohackJsonCodec.encodeDose(delLotDose),
        ])
        _ = try await CoreV3TestSupport.call("biohack.supplyWrite", [
            "dbPath": dbPath, "zone": CoreV3TestSupport.utcZone, "nowEpochSec": nowSec,
            "op": "deleteInventoryLot", "id": "lot_bpc_r3",
        ])
        let movedSameLot = try DoseEvent(
            "d_del_lot", "bpc_157", "BPC-157", 0.25, nowSec - 1_200, 4.0,
            doseAmount: 0.25, doseUnit: .mg, route: .subcutaneous, lotId: "lot_bpc_r3")
        let moveOk = try await CoreV3TestSupport.call("biohack.doseWrite", [
            "dbPath": dbPath, "zone": CoreV3TestSupport.utcZone, "nowEpochSec": nowSec,
            "op": "updateDose", "payloadJson": try BiohackJsonCodec.encodeDose(movedSameLot),
        ])
        XCTAssertEqual(moveOk["ok"] as? Bool, true, "§5.1: Moving timestamp on unchanged deleted lot must succeed")
    }

    func testCw2UnitSymbolAliasAndNoAutoLotPick() async throws {
        let dir = try CoreV3TestSupport.makeScratchDir("core_v3_cw2_p03_p16")
        defer { try? FileManager.default.removeItem(at: dir) }
        let dbPath = dir.appendingPathComponent("goose_biohack.sqlite").path
        let nowMs: Int64 = 1_797_705_000_000
        let nowSec = nowMs / 1_000
        defer { Task { await CoreV3TestSupport.release(dbPath: dbPath) } }

        _ = try await CoreV3TestSupport.call(CoreV4OpName.biohackEnsureSchema, [
            "dbPath": dbPath, "zone": CoreV3TestSupport.utcZone, "nowEpochSec": nowSec,
        ])

        // CW2 P0-3: Case-insensitive rawValue AND symbol matching (MCG, mcg, µg), still rejecting unknown units.
        for (idx, unitRaw) in ["MCG", "mcg", "µg", "mg", "G", "mL", "IU"].enumerated() {
            let draft: [String: Any] = [
                "requestId": "req_unit_\(idx)",
                "compoundId": "bpc_157",
                "compoundName": "BPC-157",
                "amount": ["known": ["value": 250.0, "unit": unitRaw]],
                "route": "ORAL",
                "formulation": "IMMEDIATE_RELEASE",
                "fedState": "AUTO",
                "when": ["now": [:]],
                "site": ["notRecorded": [:]],
                "lot": ["notRecorded": [:]],
                "note": "",
                "zoneId": "UTC",
            ]
            let preview = try await CoreV3TestSupport.call(CoreV4OpName.gooseDoseCommitPreview, [
                "draft": draft, "lots": [], "nowMs": nowMs + Int64(idx * 1_000),
            ])
            XCTAssertNil(preview["error"], "CW2 P0-3: unit '\(unitRaw)' must be accepted: \(String(describing: preview["error"]))")
            let hash = try XCTUnwrap(preview["draftHash"] as? String)
            let committed = try await CoreV3TestSupport.call(CoreV4OpName.biohackCommitDose, [
                "dbPath": dbPath, "zone": CoreV3TestSupport.utcZone,
                "draft": draft, "draftHash": hash, "tapEpochMs": nowMs + Int64(idx * 1_000),
            ])
            XCTAssertEqual(committed["status"] as? String, "COMMITTED", "CW2 P0-3: commit for unit '\(unitRaw)' failed")
        }
        let badUnitDraft: [String: Any] = [
            "requestId": "req_unit_bad",
            "compoundId": "bpc_157",
            "compoundName": "BPC-157",
            "amount": ["known": ["value": 10.0, "unit": "stone"]],
            "route": "ORAL",
            "formulation": "IMMEDIATE_RELEASE",
            "fedState": "AUTO",
            "when": ["now": [:]],
            "site": ["notRecorded": [:]],
            "lot": ["notRecorded": [:]],
            "note": "",
            "zoneId": "UTC",
        ]
        let badPreview = try await CoreV3TestSupport.call(CoreV4OpName.gooseDoseCommitPreview, [
            "draft": badUnitDraft, "lots": [], "nowMs": nowMs + 99_000,
        ])
        XCTAssertNotNil(badPreview["error"], "CW2 P0-3: unknown unit 'stone' must still be rejected")

        // CW2 P1-6: Legacy logDose with lotId == nil MUST NOT auto-debit an active vial.
        let rec = try await CoreV3TestSupport.call("biohack.reconstituteVial", [
            "dbPath": dbPath, "zone": CoreV3TestSupport.utcZone,
            "compoundId": "bpc_157", "label": "Vial A",
            "vialMg": 10.0, "diluentMl": 2.0, "targetDoseAmount": 0.25, "targetDoseUnit": "MG",
            "shelfLifeDays": 30, "route": "SUBCUTANEOUS", "formulation": "IMMEDIATE_RELEASE",
            "reconstitutedAtEpochSec": nowSec - 3_600, "deactivatePreviousLots": true,
        ])
        let lotId = try XCTUnwrap(rec["lotId"] as? String)
        let unlinked = try DoseEvent(
            "d_no_autodebit", "bpc_157", "BPC-157", 0.5, nowSec - 120, 4.0,
            doseAmount: 0.5, doseUnit: .mg, route: .subcutaneous, lotId: nil)
        let singleRes = try await CoreV3TestSupport.call("biohack.doseWrite", [
            "dbPath": dbPath, "zone": CoreV3TestSupport.utcZone, "nowEpochSec": nowSec,
            "op": "logDose", "payloadJson": try BiohackJsonCodec.encodeDose(unlinked),
        ])
        XCTAssertEqual(singleRes["ok"] as? Bool, true, "logDose with nil lotId must succeed: \(singleRes)")
        XCTAssertEqual(singleRes["changed"] as? Bool, true, "logDose with nil lotId must insert dose")
        let bench = try await CoreV3TestSupport.call("biohack.vialBench", [
            "dbPath": dbPath, "zone": CoreV3TestSupport.utcZone, "nowEpochSec": nowSec, "compoundId": "bpc_157",
        ])
        let lots = try XCTUnwrap(bench["lots"] as? [[String: Any]])
        let lotAfter = try XCTUnwrap(lots.first { ($0["id"] as? String) == lotId })
        XCTAssertEqual(try XCTUnwrap(lotAfter["remainingAmount"] as? Double), 10.0, accuracy: 1e-6,
                       "CW2 P1-6: logDose with nil lotId must NOT debit active vial")

        // CW2 P1-6 (stack path): logDoseStack with lotId == nil MUST NOT auto-debit an active vial either.
        let stackDose = try DoseEvent(
            "d_stack_no_autodebit", "bpc_157", "BPC-157", 0.5, nowSec - 60, 4.0,
            doseAmount: 0.5, doseUnit: .mg, route: .subcutaneous, lotId: nil)
        let stackRes = try await CoreV3TestSupport.call("biohack.doseWrite.stack", [
            "dbPath": dbPath, "zone": CoreV3TestSupport.utcZone, "nowEpochSec": nowSec,
            "recipeName": "Repair", "recipeSignature": "bpc_157:0.5",
            "eventsJson": [try BiohackJsonCodec.encodeDose(stackDose)],
        ])
        XCTAssertEqual(stackRes["ok"] as? Bool, true, "logDoseStack with nil lotId must succeed: \(stackRes)")
        XCTAssertEqual(stackRes["changed"] as? Bool, true, "logDoseStack with nil lotId must insert dose")
        let stackReadBack = try await CoreV3TestSupport.call("biohack.doseRead", [
            "dbPath": dbPath, "zone": CoreV3TestSupport.utcZone, "nowEpochSec": nowSec,
            "op": "getDoseById", "id": "d_stack_no_autodebit",
        ])
        let savedStackDose = try BiohackJsonCodec.decodeDose(try XCTUnwrap(stackReadBack["payloadJson"] as? String))
        XCTAssertNil(savedStackDose.lotId, "CW2 P1-6: logDoseStack must never auto-pick a lot")
        let benchAfterStack = try await CoreV3TestSupport.call("biohack.vialBench", [
            "dbPath": dbPath, "zone": CoreV3TestSupport.utcZone, "nowEpochSec": nowSec, "compoundId": "bpc_157",
        ])
        let lotsAfterStack = try XCTUnwrap(benchAfterStack["lots"] as? [[String: Any]])
        let lotAfterStack = try XCTUnwrap(lotsAfterStack.first { ($0["id"] as? String) == lotId })
        XCTAssertEqual(try XCTUnwrap(lotAfterStack["remainingAmount"] as? Double), 10.0, accuracy: 1e-6,
                       "CW2 P1-6: logDoseStack with nil lotId must NOT debit active vial")
    }
}
