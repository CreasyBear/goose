import Foundation
import StrandCore
import WhoopStore
import XCTest
@testable import NoopCore

final class FoodEnergySessionTests: XCTestCase {
    func testEnergyUsesTheAdmittedClockAndRequiresTheBodyBeforeReadingRates() async throws {
        let dir = try CoreV3TestSupport.makeScratchDir("food_energy")
        defer {
            ShadowSession.stop()
            try? FileManager.default.removeItem(at: dir)
        }
        let now = 1_600_000_000
        XCTAssertEqual(ShadowSession.start(path: dir.appendingPathComponent("store.sqlite").path,
                                           deviceId: "my-whoop", sampleNowMs: Int64(now) * 1_000), 0)
        let day = GooseDay(of: now)
        // A closed day keeps the known bucket separate from the session's automatic repair of today.
        let previous = try XCTUnwrap(day.adding(-1))
        let start = try XCTUnwrap(previous.span).lowerBound
        let store = try XCTUnwrap(ShadowSession.storeAndPath?.store)
        let daily = WhoopDailyEnergyRow(day: previous.iso, rawTotalKcal: 10, modelVersion: "fixture",
            observedSeconds: 300, inferredSeconds: 0, modeledSeconds: 0,
            uncertaintyFraction: 0.1, weightKg: 72, weightSource: .profile)
        let bucket = WhoopEnergyBucketRow(day: previous.iso, bucketStart: start + 600, durationSeconds: 300,
            basalKcal: 5, activeKcal: 5, context: "rest", evidence: "observed", uncertaintyFraction: 0.1)
        try await store.replaceWhoopEnergyWindow(
            [.init(daily: daily, activeKcalByHour: [:], buckets: [bucket])], deviceId: "my-whoop")
        let empty = try await CoreV3TestSupport.call("energy.detail", ["day": previous.iso])
        XCTAssertEqual(empty["today"] as? String, day.iso)
        XCTAssertNil(empty["dayStartTs"] as? Int)
        XCTAssertNil(empty["elapsed"] as? [String: Any])
        XCTAssertEqual((empty["points"] as? [Any])?.count, 0)

        let args: [String: Any] = [
            "sex": "female", "day": previous.iso,
            "energyProfile": ["weightKg": 72, "heightCm": 175, "age": 31, "maxHR": 184]
        ]
        let detail = try await CoreV3TestSupport.call("energy.detail", args)
        let plan = try await CoreV3TestSupport.call("energy.plan", args)
        XCTAssertEqual(detail["today"] as? String, day.iso)
        XCTAssertEqual(detail["day"] as? String, previous.iso)
        XCTAssertEqual(detail["dayStartTs"] as? Int, start)
        let points = try XCTUnwrap(detail["points"] as? [[String: Any]])
        XCTAssertEqual(points.count, 1)
        let point = try XCTUnwrap(points.first)
        XCTAssertEqual(point["start"] as? Double, 600)
        XCTAssertEqual(point["duration"] as? Double, 300)
        XCTAssertEqual(point["kcalPerMinute"] as? Double, 2)
        XCTAssertEqual(plan["today"] as? String, day.iso)
        let elapsed = try XCTUnwrap(detail["elapsed"] as? [String: Any])
        XCTAssertEqual(elapsed["dayStartSec"] as? Int, start)
        XCTAssertEqual(elapsed["dayEndSec"] as? Int, previous.span?.upperBound)
        XCTAssertEqual(elapsed["cutoffSec"] as? Int, previous.span?.upperBound)
        XCTAssertEqual(elapsed["coveredSec"] as? Int, 300)
        XCTAssertEqual(elapsed["coveredKcal"] as? Double, 10)
        XCTAssertEqual(elapsed["rateKcalPerHour"] as? Double, 120)
        let week = try await CoreV3TestSupport.call("energy.burns", args.merging([
            "from": previous.iso, "to": day.iso
        ]) { _, new in new })
        XCTAssertEqual(week["today"] as? String, day.iso)
        XCTAssertEqual(week["cutoffSec"] as? Int, now)
        XCTAssertNotNil(week["burns"] as? [[String: Any]])
    }
}
