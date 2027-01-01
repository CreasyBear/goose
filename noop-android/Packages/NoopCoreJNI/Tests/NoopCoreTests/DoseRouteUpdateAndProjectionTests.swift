import Foundation
import GooseAppState
import GooseBiohack
import GRDB
@testable import NoopCore
import XCTest

final class DoseRouteUpdateAndProjectionTests: XCTestCase {
    private let now: Int64 = 1_796_778_000
    private let perth: [String: Any] = ["offsetSec": 28_800]
    private var folder: URL!
    private var journal: String { folder.appendingPathComponent("goose_biohack.sqlite").path }

    override func setUp() async throws {
        folder = try CoreV3TestSupport.makeScratchDir("dose_route_origin")
    }

    override func tearDown() async throws {
        await CoreV3TestSupport.release(dbPath: journal)
        try? FileManager.default.removeItem(at: folder)
    }

    private func call(_ op: String, _ args: [String: Any] = [:]) async throws -> [String: Any] {
        let shared: [String: Any] = ["dbPath": journal, "zone": perth, "nowEpochSec": now]
        let answer = try await CoreV3TestSupport.call(op, shared.merging(args) { _, given in given })
        XCTAssertNil(answer["error"], "\(op) \(args): \(answer)")
        return answer
    }

    private func storedPayloadJson(_ id: String) async throws -> [String: Any] {
        let q = try DatabaseQueue(path: journal)
        defer { try? q.close() }
        let raw = try await q.read { db in
            try String.fetchOne(db, sql: "SELECT payload FROM dose_logs WHERE id = ?", arguments: [id])
        }
        let text = try XCTUnwrap(raw, "missing row \(id)")
        return try CoreV3TestSupport.parse(text)
    }

    func testWordedAmountUpdateRoundTripsNoteOnlyNonOralCorrectionAndExplicitOralControl() async throws {
        let takenAt = now - 3_600
        let initialWordedPayload = #"{"id":"dose-scoops","compoundId":"magnesium_glycinate","compoundName":"Magnesium Glycinate","doseMg":0,"takenAtEpochSec":\#(takenAt),"halfLifeHours":6,"doseUnknown":true,"sourceKind":"MANUAL","userModified":false,"utcOffsetSeconds":28800,"journalQuantity":{"amount":"2","unit":"scoops"}}"#
        _ = try await call("biohack.doseWrite", ["op": "logDose", "payloadJson": initialWordedPayload])

        // 1. Note-only update matching Android `CoreBiohackStore.encodeUpdateDosePayload` (no "route" key).
        let noteOnlyUpdate: [String: Any] = [
            "id": "dose-scoops",
            "compoundId": "magnesium_glycinate",
            "compoundName": "Magnesium Glycinate",
            "doseMg": 0,
            "takenAtEpochSec": takenAt,
            "halfLifeHours": 6,
            "doseUnknown": true,
            "note": "taken before reading",
            "overrideHalfLifeHours": NSNull(),
            "injectionSite": NSNull(),
            "injectionSiteSource": NSNull(),
            "lotId": NSNull(),
            "presetId": NSNull(),
            "sourceKind": "MANUAL",
            "userModified": false,
            "utcOffsetSeconds": 28_800,
            "journalQuantity": ["amount": "2", "unit": "scoops"],
        ]
        _ = try await call("biohack.doseWrite", ["op": "updateDose", "payloadJson": try CoreV3TestSupport.json(noteOnlyUpdate)])

        let afterNoteStored = try await storedPayloadJson("dose-scoops")
        XCTAssertNil(afterNoteStored["route"], "note-only edit must not fabricate ORAL route")
        XCTAssertEqual(afterNoteStored["note"] as? String, "taken before reading")
        XCTAssertEqual((afterNoteStored["journalQuantity"] as? [String: Any])?["amount"] as? String, "2")

        let detailAfterNote = try await call("biohack.doseDetail", ["compoundId": "magnesium_glycinate"])
        let rowAfterNote = try XCTUnwrap((detailAfterNote["history"] as? [[String: Any]])?.first)
        XCTAssertTrue(rowAfterNote["route"] == nil || rowAfterNote["route"] is NSNull)

        // 2. Explicit non-oral route correction on worded quantity keeps worded amount and persists SUBLINGUAL.
        var nonOralUpdate = noteOnlyUpdate
        nonOralUpdate["route"] = "SUBLINGUAL"
        _ = try await call("biohack.doseWrite", ["op": "updateDose", "payloadJson": try CoreV3TestSupport.json(nonOralUpdate)])

        let afterNonOralStored = try await storedPayloadJson("dose-scoops")
        XCTAssertEqual(afterNonOralStored["route"] as? String, "SUBLINGUAL")
        XCTAssertEqual((afterNonOralStored["journalQuantity"] as? [String: Any])?["unit"] as? String, "scoops")

        let detailAfterNonOral = try await call("biohack.doseDetail", ["compoundId": "magnesium_glycinate"])
        let rowAfterNonOral = try XCTUnwrap((detailAfterNonOral["history"] as? [[String: Any]])?.first)
        XCTAssertEqual(rowAfterNonOral["route"] as? String, "SUBLINGUAL")

        let decodedNonOral = try BiohackJsonCodec.decodeDose(try CoreV3TestSupport.json(afterNonOralStored))
        let nonOralRecord = CoreBiohack.toGooseDose(decodedNonOral, customs: [], overrides: [:])
        XCTAssertEqual(nonOralRecord.route, .sublingual)
        XCTAssertNil(nonOralRecord.routeUnrecorded)

        // 3. Explicit oral control on worded quantity persists ORAL instead of dropping back to omitted.
        var oralControlUpdate = noteOnlyUpdate
        oralControlUpdate["route"] = "ORAL"
        _ = try await call("biohack.doseWrite", ["op": "updateDose", "payloadJson": try CoreV3TestSupport.json(oralControlUpdate)])

        let afterOralStored = try await storedPayloadJson("dose-scoops")
        XCTAssertEqual(afterOralStored["route"] as? String, "ORAL")
        XCTAssertEqual((afterOralStored["journalQuantity"] as? [String: Any])?["amount"] as? String, "2")

        let detailAfterOral = try await call("biohack.doseDetail", ["compoundId": "magnesium_glycinate"])
        let rowAfterOral = try XCTUnwrap((detailAfterOral["history"] as? [[String: Any]])?.first)
        XCTAssertEqual(rowAfterOral["route"] as? String, "ORAL")
    }

    func testUnrecordedRouteProjectionsKeepAmountsAndTimesWithoutGuessingPkEstimatesUntilCorrected() async throws {
        let takenAt = now - 2 * 3_600
        let bedtime = now + 4 * 3_600
        let legacyCaff = #"{"id":"v1-caff","compoundId":"caffeine","compoundName":"Caffeine","doseMg":120,"takenAtEpochSec":\#(takenAt),"halfLifeHours":5.5}"#
        _ = try await call("biohack.doseWrite", ["op": "logDose", "payloadJson": legacyCaff])

        // Detail history preserves actual amount and timestamp, omits route, and never reports 0 mg or a guessed curve.
        let detail = try await call("biohack.doseDetail", ["compoundId": "caffeine"])
        XCTAssertNil(detail["activeNowCanonical"] as? Double)
        XCTAssertEqual(detail["curveSamples"] as? String, "")
        let historyRow = try XCTUnwrap((detail["history"] as? [[String: Any]])?.first)
        XCTAssertEqual(historyRow["doseAmount"] as? Double, 120.0)
        XCTAssertEqual(historyRow["takenAtEpochSec"] as? Int64 ?? Int64(historyRow["takenAtEpochSec"] as? Int ?? 0), takenAt)
        XCTAssertTrue(historyRow["route"] == nil || historyRow["route"] is NSNull)

        // Day curve refuses guessed levels as well.
        let dayCurve = try await call("biohack.channelCurveForBiologicalDay", ["compoundId": "caffeine", "logicalDayIso": "2026-12-09"])
        XCTAssertNil(dayCurve["currentAtNowCanonical"] as? Double)
        XCTAssertNil(dayCurve["dayPeakCanonical"] as? Double)

        // Snapshot24h lists caffeine under `withoutLevelIds` instead of drawing an assumed oral river.
        let snap24 = try await call("biohack.snapshot24h")
        XCTAssertEqual((snap24["onBoard"] as? [[String: Any]])?.count, 0)
        XCTAssertEqual(snap24["withoutLevelIds"] as? [String], ["caffeine"])

        // Bedtime assessment preserves `totalDailyMg` (actual amount taken) while refusing `residualMgAtBedtime`.
        let atBed = try await call("biohack.caffeineAtBedtime", ["bedtimeEpochSec": bedtime])
        XCTAssertEqual(atBed["totalDailyMg"] as? Double, 120.0)
        XCTAssertNil(atBed["residualMgAtBedtime"] as? Double)

        // Once the wearer explicitly corrects the route to ORAL, PK curves and bedtime residual activate.
        let correctedJson = try CoreV3TestSupport.json([
            "id": "v1-caff",
            "compoundId": "caffeine",
            "compoundName": "Caffeine",
            "doseMg": 120,
            "doseAmount": 120,
            "doseUnit": "MG",
            "takenAtEpochSec": takenAt,
            "halfLifeHours": 5.5,
            "route": "ORAL",
        ])
        _ = try await call("biohack.doseWrite", ["op": "updateDose", "payloadJson": correctedJson])

        let detailCorrected = try await call("biohack.doseDetail", ["compoundId": "caffeine"])
        XCTAssertGreaterThan(try XCTUnwrap(detailCorrected["activeNowCanonical"] as? Double), 0.0)
        let rowCorrected = try XCTUnwrap((detailCorrected["history"] as? [[String: Any]])?.first)
        XCTAssertEqual(rowCorrected["route"] as? String, "ORAL")
    }
}
