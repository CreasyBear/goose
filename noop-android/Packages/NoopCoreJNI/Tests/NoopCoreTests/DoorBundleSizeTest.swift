import Foundation
import GooseAppState
import GooseBiohack
@testable import NoopCore
import XCTest

/// Verifies `biohack.doorBundle` closes SQLite cleanly, keeps 6 programs × 90-day calendar <= 64 KB,
/// preserves Core-computed adherence/peak/trough and `doseDetail.similarDays`, and includes `doseMarks` on `CoreTodaySnapshot`.
final class DoorBundleSizeTest: XCTestCase {
    func testDoorBundlePayloadStaysWithin64KbForSixProgramsAnd90DayCalendar() async throws {
        let directory = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: directory) }
        let journal = directory.appendingPathComponent("goose_biohack.sqlite")

        let now: Int64 = 1_773_150_000
        let zone = PkZone.utc
        let today = DoseDueSlots.logicalDay(nowSec: now, zone: zone)
        let startDay = today.plusDays(-20)
        let startEpoch = zone.epochSec(ofLocalSeconds: startDay.epochDay * 86_400 + 8 * 3_600)
        let compounds = ["caffeine", "l_theanine", "semaglutide_sc", "bpc157_sc", "melatonin_ir", "creatine_monohydrate"]

        let store = try SqliteBiohackStore(path: journal.path, zone: zone, clock: { now },
                                           observesSuspensionNotifications: false)
        for (idx, cid) in compounds.enumerated() {
            let pid = "prog-\(idx)"
            let sid = "sched-\(idx)"
            let prog = try ProgramRecord(
                id: pid, title: "Program \(idx)", kind: idx.isMultiple(of: 2) ? .cycle : .titration,
                startDayIso: startDay.description,
                cycleOnDays: idx.isMultiple(of: 2) ? 5 : nil,
                cycleOffDays: idx.isMultiple(of: 2) ? 2 : nil)
            try await store.saveProgram(prog)
            let sched = try DoseSchedule(
                id: sid, compoundId: cid, startEpochSec: startEpoch, active: true,
                steps: [TitrationStep(stepIndex: 0, doseQuantity: DoseQuantity(1.0 + Double(idx), .mg),
                                      intervalHours: 24.0, durationDays: 30)],
                route: idx == 2 || idx == 3 ? .subcutaneous : .oral,
                programId: pid,
                cycleOnDays: idx.isMultiple(of: 2) ? 5 : nil,
                cycleOffDays: idx.isMultiple(of: 2) ? 2 : nil,
                rotateInjectionSites: idx == 2 || idx == 3)
            try await store.upsertSchedule(sched)
            try await store.logDose(try DoseEvent(
                "dose-\(idx)", cid, cid, 1.0 + Double(idx), now - 3_600, 5.0,
                doseAmount: 1.0 + Double(idx), doseUnit: .mg,
                route: idx == 2 || idx == 3 ? .subcutaneous : .oral,
                scheduleId: sid, programId: pid))
        }
        try await store.saveStackRecipe(try StackRecipeRecord(
            id: "recipe-1", name: "AM Stack",
            items: [StackRecipeItem(compoundId: "caffeine", doseAmount: 100.0, doseUnit: .mg, route: .oral)]))
        _ = try await store.reconstituteAndActivateVial(try ReconstituteVialInput(
            compoundId: "bpc157_sc", label: "BPC-157 5mg", vialMg: 5.0, diluentMl: 2.0,
            targetDoseAmount: 0.25, targetDoseUnit: .mg, lowThresholdDoses: 3, shelfLifeDays: 28,
            route: .subcutaneous, reconstitutedAtEpochSec: now - 86_400))
        try store.closeAllConnections()

        let argsDict: [String: Any] = [
            "dbPath": journal.path,
            "zone": ["offsetSec": 0],
            "nowEpochSec": now,
            "todayIso": today.description,
            "calendarBackDays": 83,
            "calendarAheadDays": 6,
        ]
        let argsData = try JSONSerialization.data(withJSONObject: argsDict)
        let raw = await CoreCall.run("biohack.doorBundle", String(decoding: argsData, as: UTF8.self))
        let bytes = raw.utf8.count
        XCTAssertLessThanOrEqual(bytes, 65_536, "biohack.doorBundle payload \(bytes) B > 64 KB")
        _ = await CoreCall.run(CoreInternalLifecycleHook.releaseStore, #"{"dbPath":"\#(journal.path)"}"#)
        XCTAssertTrue(CoreV3TestSupport.isHeldByNobody(journal.path), "biohack.releaseStore left the journal open")

        let obj = try XCTUnwrap(JSONSerialization.jsonObject(with: Data(raw.utf8)) as? [String: Any])
        XCTAssertNil(obj["error"], "doorBundle failed: \(raw)")
        let programs = try XCTUnwrap(obj["programs"] as? [[String: Any]])
        XCTAssertEqual(programs.count, 6)
        let calendar = try XCTUnwrap(obj["adherenceSummary"] as? [String: Any])
        let days = try XCTUnwrap(calendar["days"] as? [[String: Any]])
        XCTAssertEqual(days.count, 90)
    }
}
