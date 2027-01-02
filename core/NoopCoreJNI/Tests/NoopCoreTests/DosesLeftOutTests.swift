import Foundation
import GooseAppState
import GooseBiohack
import GRDB
@testable import NoopCore
import XCTest

/// A stored dose whose amount the model cannot use is in no level and no sum. The answer says that it was left out, and gives the
/// rest. On a journal as app 0.2.1 wrote it (version 5, `journal-v5-sample.sql`), updated as on a phone, with doses of that build in
/// IU of a compound measured in IU, in IU of one measured in mg, and in mL with no vial, each beside ordinary ones.
final class DosesLeftOutTests: XCTestCase {
    /// 9 December 2026, 09:00 in Perth.
    private let now: Int64 = 1_796_778_000
    private var folder: URL!
    private var journal: String { folder.appendingPathComponent("goose_biohack.sqlite").path }

    override func setUp() async throws {
        folder = try CoreV3TestSupport.makeScratchDir("doses_left_out")
        var root = URL(fileURLWithPath: #filePath)
        for _ in 0..<5 { root.deleteLastPathComponent() }  // to noop-android
        let sample = try String(contentsOf: root.appendingPathComponent("Packages/GooseBiohack/Tests/Fixtures/journal-v5-sample.sql"), encoding: .utf8)
        let file = try DatabaseQueue(path: journal)
        try await file.write { db in
            try db.execute(sql: sample)
            try db.execute(sql: "DELETE FROM dose_logs WHERE id = 'dose-unreadable'")  // no app wrote that one
            /// As 0.2.1 stored a dose that was not typed in mg, µg or g: its `doseMg` is 0.
            func dose(_ id: String, _ compound: String, _ amount: Double, _ unit: String, day: String, _ time: String) throws {
                let at = try XCTUnwrap(ISO8601DateFormatter().date(from: "\(day)T\(time):00+08:00")).timeIntervalSince1970
                let payload: [String: Any] = [
                    "id": id, "compoundId": compound, "compoundName": compound, "doseMg": 0, "takenAtEpochSec": Int(at), "halfLifeHours": 0,
                    "doseAmount": amount, "doseUnit": unit, "route": "ORAL", "formulation": "IMMEDIATE_RELEASE", "fedState": "AUTO",
                    "doseUnknown": false, "sourceKind": "MANUAL", "userModified": false, "utcOffsetSeconds": 28_800,
                ]
                try db.execute(sql: "INSERT INTO dose_logs (id, takenAt, payload, dose_amount, dose_unit) VALUES (?, ?, ?, ?, ?)",
                               arguments: [id, Int(at), try CoreV3TestSupport.json(payload), amount, unit])
            }
            try dose("d3-1", "vitamin_d3", 2_000, "IU", day: "2026-11-20", "08:00")
            try dose("d3-2", "vitamin_d3", 4_000, "IU", day: "2026-11-28", "08:00")
            try dose("sema-iu", "semaglutide_sc", 100, "IU", day: "2026-11-28", "21:05")
            try dose("sema-ml", "semaglutide_sc", 0.1, "ML", day: "2026-12-05", "21:05")
            try dose("tirzepatide-iu", "tirzepatide_sc", 10, "IU", day: "2026-12-05", "21:10")
            try dose("omega-iu", "omega_3", 500, "IU", day: "2026-11-28", "08:00")
            try dose("caffeine-ml", "caffeine", 5, "ML", day: "2026-12-08", "13:00")
            try dose("caffeine-iu", "caffeine", 100, "IU", day: "2026-12-08", "14:00")
            for (id, day, values) in [("lab-1", "2026-11-05", [30, 5.9, 4]), ("lab-2", "2026-12-08", [45, 5.6, 6.0])] {
                let readings = zip([("vitamin_d", "ng/mL"), ("hba1c", "%"), ("omega_3", "%")], values).map { marker, value in
                    ["markerKey": marker.0, "displayName": marker.0, "value": value, "unit": marker.1, "date": day, "labName": "Made-up", "qualifier": ""] as [String: Any]
                }
                try db.execute(sql: "INSERT INTO biomarker_panels (id, panelDate, payload) VALUES (?, ?, ?)",
                               arguments: [id, day, try CoreV3TestSupport.json(["panelId": id, "date": day, "labName": "Made-up", "readings": readings])])
            }
        }
        try file.close()
        let opened = try await call("biohack.ensureSchema")
        XCTAssertEqual(opened["foundVersion"] as? Int, 5)
    }

    override func tearDown() async throws {
        await CoreV3TestSupport.release(dbPath: journal)
        try? FileManager.default.removeItem(at: folder)
    }

    private func call(_ op: String, _ args: [String: Any] = [:]) async throws -> [String: Any] {
        let shared: [String: Any] = ["dbPath": journal, "zone": CoreV3TestSupport.perthZone, "nowEpochSec": now]
        let answer = try await CoreV3TestSupport.call(op, shared.merging(args) { _, given in given })
        XCTAssertNil(answer["error"], "\(op) \(args)")
        return answer
    }

    private func number(_ answer: [String: Any], _ key: String) throws -> Double { try XCTUnwrap(answer[key] as? Double, key) }

    /// What the answer says it left out: no amount, mL of unknown strength, another unit, and the words for the page.
    private func assertLeftOut(_ answer: [String: Any], _ withoutAmount: Int, _ withoutStrength: Int, _ inOtherUnit: Int, _ text: String,
                               line: UInt = #line) throws {
        let left = try XCTUnwrap(answer["dosesLeftOut"] as? [String: Any], line: line)
        XCTAssertEqual(["count", "withoutAmount", "withoutStrength", "inOtherUnit"].map { left[$0] as? Int },
                       [withoutAmount + withoutStrength + inOtherUnit, withoutAmount, withoutStrength, inOtherUnit], line: line)
        XCTAssertEqual(left["unreadable"] as? Int, 0, line: line)
        XCTAssertEqual(left["text"] as? String, text, line: line)
    }

    func testTheLabPageAddsUpWhatItCanInTheCompoundsOwnUnit() async throws {
        let page = try await call("biohack.bloodworkVault")
        let intervals = try XCTUnwrap(page["intervals"] as? [[String: Any]])
        func interval(_ marker: String) throws -> [String: Any] { try XCTUnwrap(intervals.first { $0["markerKey"] as? String == marker }, marker) }
        let days = 34.0  // 5 November to 8 December

        // In IU, of a compound measured in IU. The stored `doseMg` of these is 0.
        let vitaminD = try interval("vitamin_d")
        XCTAssertEqual(vitaminD["linkedCompoundId"] as? String, "vitamin_d3")
        XCTAssertEqual(try number(vitaminD, "meanDailyDoseCanonical"), 6_000 / days, accuracy: 1e-9)
        XCTAssertEqual(vitaminD["meanDailyDoseUnit"] as? String, "IU")
        XCTAssertNil(vitaminD["dosesLeftOut"] as? [String: Any])

        // Two doses of 0.25 mg, and beside them one in IU and one in mL.
        let sugar = try interval("hba1c")
        XCTAssertEqual(try number(sugar, "meanDailyDoseCanonical"), 0.5 / days, accuracy: 1e-12)
        XCTAssertEqual(sugar["meanDailyDoseUnit"] as? String, "MG")
        try assertLeftOut(sugar, 0, 1, 1, "2 doses left out: 1 in mL of unknown strength, 1 not in mg")

        // Taken, and nobody can say how much: no mean, and not 0.
        let omega = try interval("omega_3")
        XCTAssertEqual(omega["linkedCompoundId"] as? String, "omega_3")
        XCTAssertNil(omega["meanDailyDoseCanonical"] as? Double)
        try assertLeftOut(omega, 0, 0, 1, "1 dose left out, not in mg")
    }

    /// The two ordinary doses of semaglutide of the sample: 0.25 mg on 14 and on 21 November.
    private func semaglutide() throws -> (spec: PkCompoundSpec, doses: [PkDoseInput]) {
        let spec = try XCTUnwrap(PkCompoundCatalog.findByIdOrAlias("semaglutide_sc"))
        return (spec, try [Int64(1_794_661_500), 1_795_266_300].map {
            try PkDoseInput(id: "\($0)", compoundId: spec.id, quantity: DoseQuantity(0.25, .mg), takenAtEpochSec: $0, route: .subcutaneous)
        })
    }

    /// What those two give, and nothing else.
    private func semaglutide(at epochSec: Int64) throws -> Double {
        let (spec, doses) = try semaglutide()
        return try XCTUnwrap(GoosePkSampling.levels(spec, doses, at: [epochSec], meals: []).central.first)
    }

    func testOneSuchDoseStopsNoAnswerAndIsInNoLevel() async throws {
        let both = "2 doses left out: 1 in mL of unknown strength, 1 not in mg"
        let level = try semaglutide(at: now)
        XCTAssertGreaterThan(level, 0)

        let detail = try await call("biohack.doseDetail", ["compoundId": "semaglutide_sc"])
        XCTAssertEqual(try number(detail, "activeNowCanonical"), level, accuracy: 1e-6)
        XCTAssertEqual((detail["history"] as? [Any])?.count, 4)
        try assertLeftOut(detail, 0, 1, 1, both)

        let curve = try await call("biohack.channelCurveForBiologicalDay", ["compoundId": "semaglutide_sc", "logicalDayIso": "2026-12-09"])
        XCTAssertEqual(try number(curve, "currentAtNowCanonical"), level, accuracy: 1e-6)
        try assertLeftOut(curve, 0, 1, 1, both)

        let days = ["fromDayIso": "2026-12-08", "toDayIso": "2026-12-20", "scheduleId": "sched_semaglutide_1"]
        let horizon = try await call("biohack.programHorizon", days)
        let ahead = try XCTUnwrap((horizon["schedules"] as? [[String: Any]])?.first)
        let first = try XCTUnwrap((ahead["curvePoints"] as? [[String: Any]])?.first)
        let firstAt = try XCTUnwrap(first["epochSec"] as? Int)
        XCTAssertEqual(try number(first, "centralCanonical"), try semaglutide(at: Int64(firstAt)), accuracy: 1e-6)
        try assertLeftOut(ahead, 0, 1, 1, both)

        // The course of the sample, put in a program as the app does it.
        let stored = try await call("biohack.scheduleRead", ["activeOnly": true])
        var course = try BiohackJsonCodec.decodeSchedule(XCTUnwrap((stored["payloadsJson"] as? [String])?.first))
        course.programId = "program"
        let program = try ProgramRecord(id: "program", title: "Course", kind: .stack, startDayIso: "2026-11-14")
        _ = try await call("biohack.programWrite", [
            "op": "saveProgramBundle", "programJson": try BiohackJsonCodec.encodeProgram(program),
            "schedulesJson": [try BiohackJsonCodec.encodeSchedule(course)],
        ])
        let rollup = try await call("biohack.programResponseRollup", ["programId": "program"])
        let step = try XCTUnwrap((rollup["stepRollups"] as? [[String: Any]])?.first)
        XCTAssertEqual(try number(step, "meanActualDoseCanonical"), 0.25, accuracy: 1e-12)
        XCTAssertGreaterThan(try number(step, "meanPeakExposure"), 0)
        try assertLeftOut(rollup, 0, 1, 1, both)

        // Caffeine has ordinary doses beside every kind.
        let caffeine = try await call("biohack.doseDetail", ["compoundId": "caffeine"])
        XCTAssertGreaterThan(try number(caffeine, "activeNowCanonical"), 0)
        try assertLeftOut(caffeine, 1, 1, 1, "3 doses left out: 1 with no amount, 1 in mL of unknown strength, 1 not in mg")
    }

    func testALevelNobodyCanGiveIsNotZero() async throws {
        // Taken, and the only dose cannot be used.
        let detail = try await call("biohack.doseDetail", ["compoundId": "tirzepatide_sc"])
        XCTAssertNil(detail["activeNowCanonical"] as? Double)
        XCTAssertEqual(detail["curveSamples"] as? String, "")
        XCTAssertEqual((detail["history"] as? [Any])?.count, 1)
        try assertLeftOut(detail, 0, 0, 1, "1 dose left out, not in mg")
        let curve = try await call("biohack.channelCurveForBiologicalDay", ["compoundId": "tirzepatide_sc", "logicalDayIso": "2026-12-09"])
        XCTAssertNil(curve["currentAtNowCanonical"] as? Double)
        XCTAssertNil(curve["dayPeakCanonical"] as? Double)
        XCTAssertEqual(curve["rawCanonicalSamples"] as? String, "")

        // In IU of a compound measured in IU: nothing is left out, and the compound has no curve.
        let vitaminD = try await call("biohack.doseDetail", ["compoundId": "vitamin_d3"])
        XCTAssertNil(vitaminD["activeNowCanonical"] as? Double)
        XCTAssertEqual((vitaminD["history"] as? [Any])?.count, 2)
        XCTAssertNil(vitaminD["dosesLeftOut"] as? [String: Any])
    }

    func testTheExposureOfEachDayIsMadeOfTheUsableDoses() async throws {
        func exposure(_ compound: String) async throws -> [[String: Any]] {
            let detail = try await call("biohack.doseDetail", [
                "compoundId": compound, "startDayIso": "2026-11-27", "endDayIso": "2026-12-08",
                // The core gives the days only to a caller that asks for an outcome.
                "outcomes": [["key": "resting_hr", "polarity": "LOWER_IS_FAVORABLE",
                              "values": [52.0, 53.0, 52.5, 54.0, 53.5, 52.0, 51.5, 53.0, 54.5, 52.0, 53.0, 52.5]]],
            ])
            let analysis = try XCTUnwrap(detail["analysis"] as? [String: Any], compound)
            return try XCTUnwrap(analysis["dailyExposure"] as? [[String: Any]], compound)
        }
        let (spec, doses) = try semaglutide()
        let from = try XCTUnwrap(PkLocalDate(iso: "2026-11-27"))
        let expected = try PkDailyExposureSummary.evaluate(
            compound: spec, doses: doses, days: (0..<12).map { from.plusDays($0) }, zone: .fixed(offsetSec: 28_800))
        let days = try await exposure("semaglutide_sc")
        XCTAssertEqual(days.map { $0["dayIso"] as? String }, expected.map(\.dayIso))
        for (day, only) in zip(days, expected) {
            XCTAssertEqual(try number(day, "peakCanonical"), only.peakCanonical, accuracy: 1e-9, only.dayIso)
            XCTAssertEqual(try number(day, "auc24CanonicalHours"), only.auc24CanonicalHours, accuracy: 1e-9, only.dayIso)
        }

        // Nobody can give a level, so there are no days, and not twelve days of 0.
        let unusable = try await exposure("tirzepatide_sc"), withoutCurve = try await exposure("vitamin_d3")
        XCTAssertTrue(unusable.isEmpty && withoutCurve.isEmpty)
    }

    func testCaffeineAtBedtimeSaysWhatItLeftOut() async throws {
        // 8 December, 22:45: 63 mg from food, and beside it one with no amount, one in mL and one in IU in the 72 hours before.
        let bedtime: Int64 = 1_796_741_100
        let atBed = try await call("biohack.caffeineAtBedtime", ["bedtimeEpochSec": bedtime])
        let level = try await call("biohack.caffeineOnBoard", ["atEpochSec": bedtime])
        XCTAssertGreaterThan(try number(atBed, "residualMgAtBedtime"), 0)
        XCTAssertEqual(try number(atBed, "residualMgAtBedtime"), try number(level, "activeMg"), accuracy: 1e-6)
        XCTAssertEqual(try number(atBed, "totalDailyMg"), 63, accuracy: 1e-9)
        XCTAssertEqual(atBed["todayDoseCount"] as? Int, 3)
        XCTAssertEqual(try number(atBed, "hoursSinceLastDose"), 8.75, accuracy: 1e-9)
        try assertLeftOut(atBed, 1, 1, 1, "3 doses left out: 1 with no amount, 1 in mL of unknown strength, 1 not in mg")

        // Two nights before there is only the one with no amount: nobody knows what is left, and it is not "0 mg".
        let unknown = try await call("biohack.caffeineAtBedtime", ["bedtimeEpochSec": bedtime - 2 * 86_400])
        for amount in ["residualMgAtBedtime", "totalDailyMg", "depotMgAtBedtime", "totalBodyMgAtBedtime"] {
            XCTAssertNil(unknown[amount] as? Double, amount)
        }
        XCTAssertNil(unknown["riskTier"] as? String)
        XCTAssertEqual(unknown["summary"] as? String, "1 dose left out, with no amount")
        try assertLeftOut(unknown, 1, 0, 0, "1 dose left out, with no amount")
    }

    /// The rows of the Doses page: every one that has a level says what that level left out, and a compound that has none is
    /// named once (`GooseOnBoard.withoutLevelIds`), with no row of its own.
    /// The curve of a dose that is about to be logged stands on the stored ones. Those that it cannot use are named, and so is the new one
    /// when nobody typed its amount: the figure at bedtime is without it then, and is no "0 mg".
    func testThePreviewSaysWhichDosesItIsWithout() async throws {
        let draft: [String: Any] = ["id": "draft", "compoundId": "semaglutide_sc", "amount": 0.25, "unit": "MG", "takenAtEpochSec": now,
                                    "route": "SUBCUTANEOUS"]
        try assertLeftOut(try await call("biohack.dosePreview", ["draft": draft]), 0, 1, 1,
                          "2 doses left out: 1 in mL of unknown strength, 1 not in mg")
        let unrecorded = try await call("biohack.dosePreview", ["draft": draft.merging(["doseUnknown": true]) { $1 }])
        try assertLeftOut(unrecorded, 1, 1, 1, "3 doses left out: 1 with no amount, 1 in mL of unknown strength, 1 not in mg")
    }

    func testTheRowsOfTheDosesPageSayWhatTheirLevelLeftOut() async throws {
        let page = try await call("biohack.snapshot24h")
        let rows = try XCTUnwrap(page["onBoard"] as? [[String: Any]])
        func row(_ compound: String) throws -> [String: Any] {
            try XCTUnwrap(rows.first { $0["compoundId"] as? String == compound }, compound)
        }

        // Two ordinary doses, and beside them one in IU and one in mL. The row is not called `semaglutide`: that name is
        // this file's own function for the level, and a local one would hide it.
        let semaRow = try row("semaglutide_sc")
        XCTAssertEqual(try number(semaRow, "activeNowCanonical"), try semaglutide(at: now), accuracy: 1e-6)
        try assertLeftOut(semaRow, 0, 1, 1, "2 doses left out: 1 in mL of unknown strength, 1 not in mg")

        // Caffeine has every kind beside its ordinary doses.
        try assertLeftOut(try row("caffeine"), 1, 1, 1, "3 doses left out: 1 with no amount, 1 in mL of unknown strength, 1 not in mg")

        // Vitamin D3 has no curve, so it has no row at all, and nothing of it is said twice.
        XCTAssertNil(rows.first { $0["compoundId"] as? String == "vitamin_d3" })
        let named = (page["withoutLevelIds"] as? [String] ?? []) + rows.compactMap { $0["compoundId"] as? String }
        XCTAssertEqual(named.count, Set(named).count, "a compound is named once")
    }
}
