import Foundation
import GRDB
import StrandAnalytics
@testable import StrandCore
import WhoopStore
import XCTest

/// A watch's SDNN is never taken for HRV and never makes a Recovery, from the import to what a page asks for (`AppleHealthDay`).
@MainActor
final class WatchDayTests: XCTestCase {
    private let strap = "whoop-SYNTH03"

    override func setUp() {
        super.setUp()
        MainActor.assumeIsolated { CoreAnalysis.Background.resetForTesting(background: false) }
    }

    override func tearDown() {
        MainActor.assumeIsolated { CoreAnalysis.Background.resetForTesting(background: true) }
        super.tearDown()
    }

    private func day(_ ago: Int) -> String {
        HostTimeZone.dayKey(for: Calendar.current.date(byAdding: .day, value: -ago, to: Date())!)
    }

    private func night(_ ago: Int, hrv: Double? = nil, sdnn: Double? = nil) -> DailyMetric {
        DailyMetric(day: day(ago), totalSleepMin: 430, efficiency: nil, deepMin: nil, remMin: nil, lightMin: nil, disturbances: nil,
                    restingHr: 52 + ago % 3, avgHrv: hrv, recovery: nil, strain: nil, exerciseCount: nil, avgSdnn: sdnn)
    }

    /// Twelve nights of a watch, more than a baseline needs.
    private func watch(_ store: WhoopStore) async throws {
        _ = try await store.upsertDailyMetrics((1...12).map { night($0, sdnn: 44 + Double($0 % 4)) },
                                               deviceId: MetricResolver.appleHealthSource)
    }

    private func pass(_ store: WhoopStore) async -> StoreReader {
        let me = CoreAnalysis.Profile(age: 41, sex: "male", weightKg: 82, heightCm: 181, hrMaxOverride: 0)
        _ = await CoreAnalysis.runWithOutcome(store: store, deviceId: strap, profile: me, days: 21)
        return StoreReader(store: store, activeDeviceId: strap, registeredWhoopIds: [])
    }

    func testANightThatOnlyAWatchMeasuredHasNoRecoveryAndSaysWhy() async throws {
        let store = try await WhoopStore.inMemory()
        try await watch(store)
        let reader = await pass(store)
        var stored = 0
        for id in try await store.distinctDailyMetricDeviceIds() {
            stored += try await store.dailyMetrics(deviceId: id, from: "0000-01-01", to: "9999-12-31")
                .filter { $0.recovery != nil }.count
        }
        XCTAssertEqual(stored, 0)
        let scores = try await CoreRead.scores(from: day(12), to: day(1), reader: reader)
        XCTAssertTrue(scores.allSatisfy { $0.charge == nil })
        let why = try await CoreRead.chargeProvenanceRangeChecked(from: day(12), to: day(1), reader: reader)
        XCTAssertEqual(why.map(\.reason), Array(repeating: "watch_only", count: 12))
        XCTAssertTrue(why.allSatisfy { $0.scoreRaw == nil })
    }

    /// Before, the watch's day kept the ring's out, and the night was scored from the SDNN.
    func testANightThatARingMeasuredTooIsScoredFromTheRing() async throws {
        let store = try await WhoopStore.inMemory()
        try await watch(store)
        _ = try await store.upsertDailyMetrics((1...12).map { night($0, hrv: 58 + Double($0 % 4)) }, deviceId: "oura-import")
        let reader = await pass(store)
        let scored = try await CoreRead.scores(from: day(12), to: day(1), reader: reader).filter { $0.charge != nil }
        // The first seven nights are what the others are compared with.
        XCTAssertEqual(scored.map(\.day), [5, 4, 3, 2, 1].map(day))
        XCTAssertTrue(scored.allSatisfy { $0.charge?.source == .otherDevice && $0.charge?.device == "Oura" })
        let first = try await CoreRead.chargeProvenanceChecked(day(12), reader: reader)
        XCTAssertNil(first.scoreRaw)
        XCTAssertNotEqual(first.reason, "watch_only")
    }

    func testAnExportKeepsTheSDNNUnderItsOwnName() async throws {
        let file = FileManager.default.temporaryDirectory.appendingPathComponent("watch-\(UUID().uuidString).xml")
        defer { try? FileManager.default.removeItem(at: file) }
        try Data("""
            <?xml version="1.0" encoding="UTF-8"?>
            <HealthData locale="en_US">
              <Record type="HKQuantityTypeIdentifierHeartRateVariabilitySDNN" sourceName="Watch" unit="ms" value="47"
                  startDate="2025-04-02 08:00:00 +0000" endDate="2025-04-02 08:00:01 +0000"/>
            </HealthData>
            """.utf8).write(to: file)
        let store = try await WhoopStore.inMemory()
        _ = try await AppleHealthImport.importExport(url: file, into: store, deviceId: MetricResolver.appleHealthSource)
        let rows = try await store.dailyMetrics(deviceId: MetricResolver.appleHealthSource, from: "2025-04-01", to: "2025-04-03")
        XCTAssertEqual(rows.map(\.avgSdnn), [47])
        XCTAssertEqual(rows.map(\.avgHrv), [nil])
    }
}
