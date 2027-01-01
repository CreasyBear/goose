import Foundation
import GooseBiohack
@testable import NoopCore
import XCTest

final class CoreVialConfirmationTests: XCTestCase {
    func testAndroidPreviewRoundTripFailsClosedThenSavesOnceAndKeepsLegacyInput() async throws {
        let dir = try CoreV3TestSupport.makeScratchDir("vial_confirmation")
        defer { try? FileManager.default.removeItem(at: dir) }
        let path = dir.appendingPathComponent("journal.sqlite").path
        let four = try XCTUnwrap(PkLocalDate(iso: "2026-12-19")).atStartOfDay(.utc) + 14_400
        let store = try SqliteBiohackStore(path: path, zone: .utc, clock: { four }, observesSuspensionNotifications: false)
        let revision = try await store.journalRevision()
        try store.closeAllConnections()
        let draft: [String: Any] = [
            "compoundId": "semaglutide_sc", "amount": 10, "unit": "MG", "diluentMl": 2,
            "dose": 250, "doseUnit": "MCG", "useWithinDays": 30
        ]
        var args: [String: Any] = ["dbPath": path, "zone": CoreV3TestSupport.utcZone, "draft": draft, "nowEpochSec": four - 60]
        let before = try await CoreV3TestSupport.call("biohack.vialDraft", args)
        XCTAssertEqual(before["mixedDayIso"] as? String, "2026-12-18")
        args["nowEpochSec"] = four
        let after = try await CoreV3TestSupport.call("biohack.vialDraft", args)
        XCTAssertEqual(after["lastDayIso"] as? String, "2027-01-18")
        args["confirmation"] = ["revision": revision]
        let incomplete = try await CoreV3TestSupport.call("biohack.saveVial", args)
        XCTAssertNotNil(incomplete["error"])
        args["confirmation"] = ["revision": revision, "answer": before] as [String: Any]
        let stale = try await CoreV3TestSupport.call("biohack.saveVial", args)
        XCTAssertEqual(stale["error"] as? String, "stale")
        XCTAssertNil(stale["lotId"])
        args["confirmation"] = ["revision": revision, "answer": after] as [String: Any]
        let saved = try await CoreV3TestSupport.call("biohack.saveVial", args)
        XCTAssertNil(saved["error"])
        XCTAssertEqual(saved["mixedAtEpochSec"] as? Int64, four)
        XCTAssertEqual(saved["lastDayIso"] as? String, "2027-01-18")
        let duplicate = try await CoreV3TestSupport.call("biohack.saveVial", args)
        XCTAssertEqual(duplicate["error"] as? String, "stale")
        args.removeValue(forKey: "confirmation")
        let legacy = try await CoreV3TestSupport.call("biohack.saveVial", args)
        XCTAssertNil(legacy["error"])
        XCTAssertNotEqual(legacy["lotId"] as? String, saved["lotId"] as? String)
        let reopened = try SqliteBiohackStore(path: path, zone: .utc, clock: { four }, observesSuspensionNotifications: false)
        defer { try? reopened.closeAllConnections() }
        let lots = try await reopened.listInventoryLots(compoundId: nil, activeOnly: false)
        let undos = try await reopened.undoable()
        XCTAssertEqual(lots.count, 2)
        XCTAssertEqual(undos.count, 2)
    }
}
