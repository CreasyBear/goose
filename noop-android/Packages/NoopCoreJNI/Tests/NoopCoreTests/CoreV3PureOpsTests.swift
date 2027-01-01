import Foundation
import GooseAppState
import GooseBiohack
import GRDB
@testable import NoopCore
import XCTest

enum CoreV3TestSupport {
    static func json(_ obj: [String: Any]) throws -> String {
        String(decoding: try JSONSerialization.data(withJSONObject: obj), as: UTF8.self)
    }

    static func parse(_ raw: String) throws -> [String: Any] {
        try XCTUnwrap(JSONSerialization.jsonObject(with: Data(raw.utf8)) as? [String: Any])
    }

    static func call(_ op: String, _ obj: [String: Any]) async throws -> [String: Any] {
        let raw = await CoreCall.run(op, try json(obj))
        return try parse(raw)
    }

    /// What cards that print every due dose hand back with a take: the amount of each, from the answer of `biohack.dueGroups`.
    static func shown(_ due: [String: Any]) -> [[String: Any]] {
        ((due["dueGroups"] as? [[String: Any]]) ?? []).flatMap { ($0["items"] as? [[String: Any]]) ?? [] }
    }

    /// True when no connection holds the file any more. SQLite takes a file out of WAL mode only for the one connection that has it
    /// alone, and answers "locked" while any other is open, also one that only reads. The `-wal` and the `-shm` do not tell: Apple's
    /// SQLite leaves both behind, empty, when a connection that can only read was the first to open the file.
    static func isHeldByNobody(_ path: String) -> Bool {
        guard let queue = try? DatabaseQueue(path: path) else { return false }
        defer { try? queue.close() }
        return (try? queue.writeWithoutTransaction { try String.fetchOne($0, sql: "PRAGMA journal_mode=DELETE") }) == "delete"
    }

    static func makeScratchDir(_ prefix: String = "core_v3") throws -> URL {
        let dir = FileManager.default.temporaryDirectory
            .appendingPathComponent("\(prefix)_\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        return dir
    }

    static func release(dbPath: String) async {
        _ = await CoreCall.run(CoreInternalLifecycleHook.releaseStore, #"{"dbPath":"\#(dbPath)"}"#)
    }

    static let utcZone: [String: Any] = ["offsetSec": 0]
    static let perthZone: [String: Any] = ["offsetSec": 28_800]
}

final class CoreV3PureOpsTests: XCTestCase {
    func testHardwareConsoleOfflineWhenNoDeviceAndReadyWhenBonded() async throws {
        // Success: unpaired reports OFFLINE (D11)
        let offline = try await CoreV3TestSupport.call("goose.hardwareConsole", [
            "drainSource": "NONE",
            "bondState": "NO_DEVICE",
        ])
        XCTAssertEqual(offline["availabilityStatus"] as? String, "OFFLINE")

        // Bonded reports READY
        let ready = try await CoreV3TestSupport.call("goose.hardwareConsole", [
            "drainSource": "NONE",
            "bondState": "BONDED",
            "batteryPct": 72.0,
        ])
        XCTAssertEqual(ready["availabilityStatus"] as? String, "READY")

        // P2: UNBONDED (matching StrapHubScreen.kt) also reports OFFLINE
        let unbonded = try await CoreV3TestSupport.call("goose.hardwareConsole", [
            "drainSource": "NONE",
            "bondState": "UNBONDED",
        ])
        XCTAssertEqual(unbonded["availabilityStatus"] as? String, "OFFLINE")

        // Refusal: invalid JSON type
        let bad = try await CoreV3TestSupport.call("goose.hardwareConsole", [
            "batteryPct": "not-a-number",
        ])
        XCTAssertNotNil(bad["error"])
    }

    func testPhaseLockNightCurvesAndStaleFence() async throws {
        let t0: Int64 = 1_797_700_000
        let night: [String: Any] = [
            "dayIso": "2026-12-19",
            "triggerEpochs": ["LAST_CAF": t0],
            "restingHrBpm": 52.0,
            "hrvMs": 68.0,
            "sleepMinutes": 420.0,
            "nadirEpochSec": t0 + 7_200,
            "hrEpochs": [t0, t0 + 1_800, t0 + 3_600],
            "hrBpms": [60.0, 56.0, 52.0],
        ]
        let ok = try await CoreV3TestSupport.call("goose.phaseLockNightCurves", [
            "trigger": "LAST_CAF",
            "nights": [night],
            "cursor": 0,
            "limit": 7,
            "storeGeneration": 1,
            "coreStoreRevision": 5,
            "journalRevision": 2,
            "foodRevision": 1,
        ])
        XCTAssertNil(ok["error"])
        XCTAssertEqual((ok["nights"] as? [[String: Any]])?.count, 1)

        // Refusal: stale composite fence token
        let stale = try await CoreV3TestSupport.call("goose.phaseLockNightCurves", [
            "trigger": "LAST_CAF",
            "nights": [night],
            "cursor": 1,
            "storeGeneration": 1,
            "coreStoreRevision": 5,
            "journalRevision": 2,
            "foodRevision": 1,
            "expectedCompositeFence": [
                "storeGeneration": 1,
                "coreStoreRevision": 5,
                "journalRevision": 999,
                "foodRevision": 1,
            ],
        ])
        XCTAssertTrue((stale["error"] as? String)?.contains("STALE_SNAPSHOT_TOKEN") == true)
    }

    func testSpacetime36hAndRrWindowSuccessAndRefusal() async throws {
        let start: Int64 = 1_797_710_400
        let st = try await CoreV3TestSupport.call("goose.spacetime36h", [
            "windowStartEpochSec": start,
            "windowEndEpochSec": start + 86_400,
            "rawHr": [["epochSec": start, "bpm": 58.0], ["epochSec": start + 60, "bpm": 57.0]],
        ])
        XCTAssertEqual(st["hrStepSec"] as? Int, 60)

        let stBad = try await CoreV3TestSupport.call("goose.spacetime36h", [
            "windowStartEpochSec": "bad",
        ])
        XCTAssertNotNil(stBad["error"])

        let rr = try await CoreV3TestSupport.call("goose.rrWindow", [
            "windowStartEpochSec": start,
            "windowDurationSec": 3600.0,
            "beats": [
                ["epochSec": Double(start) + 1.0, "rrMs": 950.0],
                ["epochSec": Double(start) + 1.95, "rrMs": 960.0],
                ["epochSec": Double(start) + 6.0, "rrMs": 940.0], // >2.5s gap
            ],
        ])
        XCTAssertNil(rr["error"])
        XCTAssertEqual((rr["gaps"] as? [[String: Any]])?.count, 1)

        let rrBad = try await CoreV3TestSupport.call("goose.rrWindow", ["beats": "nope"])
        XCTAssertNotNil(rrBad["error"])
    }

    func testVitalBandsMinNWarmupAndCalibrated() async throws {
        // 0 nights -> historyState = none, inUsualRange = nil
        let none = try await CoreV3TestSupport.call(CoreV4OpName.gooseVitalBands, [
            "metrics": [[
                "metricKey": "hrv", "value": 62.0, "unit": "ms",
                "history": [], "populationLow": 40.0, "populationHigh": 120.0,
            ]],
        ])
        let b0 = try XCTUnwrap((none["bands"] as? [[String: Any]])?.first)
        XCTAssertNil(b0["inUsualRange"])
        XCTAssertNotNil(b0["historyState"] as? [String: Any])

        // 8 nights (< 14) -> warmingUp, no invented band or inUsualRange
        let warm = try await CoreV3TestSupport.call(CoreV4OpName.gooseVitalBands, [
            "metrics": [[
                "metricKey": "hrv", "value": 62.0, "unit": "ms",
                "history": Array(repeating: 60.0, count: 8),
                "populationLow": 40.0, "populationHigh": 120.0,
            ]],
        ])
        let b1 = try XCTUnwrap((warm["bands"] as? [[String: Any]])?.first)
        XCTAssertNil(b1["inUsualRange"])
        XCTAssertNil(b1["low"])
        XCTAssertNil(b1["high"])

        // 20 nights -> calibrated with non-nil inUsualRange
        let cal = try await CoreV3TestSupport.call(CoreV4OpName.gooseVitalBands, [
            "metrics": [[
                "metricKey": "hrv", "value": 62.0, "unit": "ms",
                "history": (0..<20).map { 60.0 + Double($0 % 5) },
                "populationLow": 40.0, "populationHigh": 120.0,
            ]],
        ])
        let b2 = try XCTUnwrap((cal["bands"] as? [[String: Any]])?.first)
        XCTAssertEqual(b2["inUsualRange"] as? Bool, true)
        XCTAssertNotNil(b2["low"])
        XCTAssertNotNil(b2["high"])

        // P2: 14+ valid nights followed by a long wear gap (untrusted/stale baseline) MUST NOT invent min/max band
        var staleHist: [Any] = (0..<16).map { 60.0 + Double($0 % 5) }
        staleHist.append(contentsOf: Array(repeating: NSNull(), count: 30))
        let stale = try await CoreV3TestSupport.call(CoreV4OpName.gooseVitalBands, [
            "metrics": [[
                "metricKey": "hrv", "value": 62.0, "unit": "ms",
                "history": staleHist,
                "populationLow": 40.0, "populationHigh": 120.0,
            ]],
        ])
        let bStale = try XCTUnwrap((stale["bands"] as? [[String: Any]])?.first)
        XCTAssertNil(bStale["low"], "Untrusted baseline must not fall back to raw min")
        XCTAssertNil(bStale["high"], "Untrusted baseline must not fall back to raw max")
        XCTAssertNil(bStale["inUsualRange"])

        // Refusal: malformed args
        let bad = try await CoreV3TestSupport.call(CoreV4OpName.gooseVitalBands, ["metrics": "bad"])
        XCTAssertNotNil(bad["error"])
    }

    func testDoseCommitPreviewPureNoDrawWithoutLotConcentration() async throws {
        let nowMs: Int64 = 1_797_705_000_000
        let draft: [String: Any] = [
            "requestId": "req_preview_1",
            "compoundId": "semaglutide_sc",
            "compoundName": "Semaglutide",
            "amount": ["known": ["value": 0.5, "unit": "mg"]],
            "route": "SUBCUTANEOUS",
            "formulation": "IMMEDIATE_RELEASE",
            "fedState": "AUTO",
            "site": ["notRecorded": [:]],
            "lot": ["notRecorded": [:]],
            "when": ["now": [:]],
            "note": "",
            "zoneId": "UTC",
        ]
        let res = try await CoreV3TestSupport.call(CoreV4OpName.gooseDoseCommitPreview, [
            "draft": draft,
            "lots": [],
            "nowMs": nowMs,
        ])
        XCTAssertNil(res["error"])
        XCTAssertNil(res["draw"], "Must NEVER invent syringe draw units without known lot concentration")
        XCTAssertEqual((res["blockers"] as? [String]) ?? [], [])
        let sentence = try XCTUnwrap(res["sentence"] as? String)
        XCTAssertTrue(sentence.contains("0.5 mg Semaglutide"))
        XCTAssertTrue(sentence.contains("site not recorded"))
        XCTAssertNotNil(res["draftHash"] as? String)

        // With known vial concentration (5 mg / 2 mL = 2.5 mg/mL -> 0.5 mg = 0.2 mL = 20 U)
        let withLot: [String: Any] = [
            "requestId": "req_preview_2",
            "compoundId": "semaglutide_sc",
            "compoundName": "Semaglutide",
            "amount": ["known": ["value": 0.5, "unit": "mg"]],
            "route": "SUBCUTANEOUS",
            "formulation": "IMMEDIATE_RELEASE",
            "fedState": "AUTO",
            "site": ["confirmed": ["siteCode": "LEFT_QUAD", "source": "userPicked"]],
            "lot": ["confirmed": ["lotId": "lot_1", "source": "userPicked"]],
            "when": ["now": [:]],
            "note": "",
            "zoneId": "UTC",
        ]
        let lotRes = try await CoreV3TestSupport.call(CoreV4OpName.gooseDoseCommitPreview, [
            "draft": withLot,
            "lots": [[
                "id": "lot_1", "compoundId": "semaglutide_sc", "label": "vialA",
                "initialAmount": 5.0, "remainingAmount": 4.0, "unitLabel": "mg",
                "vialMg": 5.0, "diluentMl": 2.0, "expiresAtEpochSec": 1_800_000_000,
            ]],
            "nowMs": nowMs,
        ])
        let draw = try XCTUnwrap(lotRes["draw"] as? [String: Any])
        XCTAssertEqual(try XCTUnwrap(draw["units"] as? Double), 20.0, accuracy: 1e-6)

        // P1-7: Nonexistent lot MUST block with unknownLot
        let unknownLotRes = try await CoreV3TestSupport.call(CoreV4OpName.gooseDoseCommitPreview, [
            "draft": withLot,
            "lots": [],
            "nowMs": nowMs,
        ])
        XCTAssertTrue(((unknownLotRes["blockers"] as? [String]) ?? []).contains("unknownLot"))
        XCTAssertNil(unknownLotRes["draw"])

        // P1-7: Wrong-compound lot (semaglutide dose with bpc_157 vial) MUST block with lotCompoundMismatch & nil draw
        let wrongCompoundRes = try await CoreV3TestSupport.call(CoreV4OpName.gooseDoseCommitPreview, [
            "draft": withLot,
            "lots": [[
                "id": "lot_1", "compoundId": "bpc_157", "label": "bpcVial",
                "initialAmount": 5.0, "remainingAmount": 4.0, "unitLabel": "mg",
                "vialMg": 5.0, "diluentMl": 2.0, "expiresAtEpochSec": 1_800_000_000,
            ]],
            "nowMs": nowMs,
        ])
        XCTAssertTrue(((wrongCompoundRes["blockers"] as? [String]) ?? []).contains("lotCompoundMismatch"))
        XCTAssertNil(wrongCompoundRes["draw"])

        // P1-8: Unknown route MUST fail (never default silently to ORAL)
        var badRouteDraft = draft
        badRouteDraft["route"] = "SUBQ"
        let badRoute = try await CoreV3TestSupport.call(CoreV4OpName.gooseDoseCommitPreview, [
            "draft": badRouteDraft, "lots": [], "nowMs": nowMs,
        ])
        XCTAssertNotNil(badRoute["error"])

        // P1-8: Different compoundName produces a different draftHash
        var renamedDraft = draft
        renamedDraft["compoundName"] = "Caffeine"
        let renamedRes = try await CoreV3TestSupport.call(CoreV4OpName.gooseDoseCommitPreview, [
            "draft": renamedDraft, "lots": [], "nowMs": nowMs,
        ])
        XCTAssertNotEqual(res["draftHash"] as? String, renamedRes["draftHash"] as? String)

        // P1-8: Oral dose with confirmed LEFT_QUAD site MUST block with invalidSiteForRoute
        var oralSited = draft
        oralSited["route"] = "ORAL"
        oralSited["site"] = ["confirmed": ["siteCode": "LEFT_QUAD", "source": "userPicked"]]
        let oralSitedRes = try await CoreV3TestSupport.call(CoreV4OpName.gooseDoseCommitPreview, [
            "draft": oralSited, "lots": [], "nowMs": nowMs,
        ])
        XCTAssertTrue(((oralSitedRes["blockers"] as? [String]) ?? []).contains("invalidSiteForRoute"))

        // Refusal: invalid payload
        let bad = try await CoreV3TestSupport.call(CoreV4OpName.gooseDoseCommitPreview, ["draft": "bad"])
        XCTAssertNotNil(bad["error"])
    }

    func testFoodTargetsAndCheckinSummaryHelpersAndOps() async throws {
        let low = CoreGoose.FoodTargets.forCalories(kcal: 1200)
        XCTAssertEqual(low.fiberTargetGrams, 25.0, accuracy: 1e-6) // 25g floor
        XCTAssertTrue(low.citation.contains("14 g per 1,000 kcal"))

        let high = CoreGoose.FoodTargets.forCalories(kcal: 2500)
        XCTAssertEqual(high.fiberTargetGrams, 35.0, accuracy: 1e-6)

        let ftOp = try await CoreV3TestSupport.call("goose.foodTargets", ["kcal": 2500.0])
        XCTAssertEqual(try XCTUnwrap(ftOp["fiberTargetGrams"] as? Double), 35.0, accuracy: 1e-6)
        let ftBad = try await CoreV3TestSupport.call("goose.foodTargets", ["kcal": "nope"])
        XCTAssertNotNil(ftBad["error"])

        let summary = CoreGoose.CheckinSummary.compute(answeredCount: 5, totalCount: 7)
        XCTAssertEqual(summary.answered, 5)
        XCTAssertEqual(summary.total, 7)

        let csOp = try await CoreV3TestSupport.call("goose.checkinSummary", ["answeredCount": 3, "totalCount": 7])
        XCTAssertEqual(csOp["answered"] as? Int, 3)
        XCTAssertEqual(csOp["total"] as? Int, 7)
        let csBad = try await CoreV3TestSupport.call("goose.checkinSummary", ["answeredCount": "bad"])
        XCTAssertNotNil(csBad["error"])
    }
}
