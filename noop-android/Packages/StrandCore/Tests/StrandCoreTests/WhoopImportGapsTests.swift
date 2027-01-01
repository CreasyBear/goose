import XCTest
import StrandCore
import WhoopStore

/// What a WHOOP export leaves blank stays blank.
final class WhoopImportGapsTests: XCTestCase {
    private func imported(cycles nights: Int) async throws -> WhoopStore {
        let folder = FileManager.default.temporaryDirectory.appendingPathComponent("whoop-gaps-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: folder) }
        let cycles = (1...nights).map { "2024-01-0\($0) 23:00:00,2024-01-0\($0 + 1) 23:00:00,UTC+00:00,\(50 + $0),\(60 - $0)" }
        try (["Cycle start time,Cycle end time,Cycle timezone,Resting heart rate (bpm),Heart rate variability (ms)"] + cycles)
            .joined(separator: "\n").write(to: folder.appendingPathComponent("physiological_cycles.csv"), atomically: true, encoding: .utf8)
        try """
        Cycle start time,Cycle timezone,Sleep onset,Wake onset,Asleep duration (min),Light sleep duration (min),Deep (SWS) duration (min),REM duration (min),Awake duration (min)
        2024-01-01 23:00:00,UTC+00:00,2024-01-01 23:00:00,2024-01-02 06:00:00,400,240,,80,20
        """.write(to: folder.appendingPathComponent("sleeps.csv"), atomically: true, encoding: .utf8)
        try """
        Cycle start time,Workout start time,Workout end time,Cycle timezone,Activity name,HR Zone 1 %,HR Zone 2 %,HR Zone 3 %,HR Zone 4 %,HR Zone 5 %
        2024-01-01 23:00:00,2024-01-02 17:00:00,2024-01-02 18:00:00,UTC+00:00,Running,,,,,
        2024-01-02 23:00:00,2024-01-03 17:00:00,2024-01-03 18:00:00,UTC+00:00,Running,50,50,,,
        """.write(to: folder.appendingPathComponent("workouts.csv"), atomically: true, encoding: .utf8)
        let store = try await WhoopStore.inMemory()
        _ = try await WhoopImporter.importExport(url: folder, into: store, deviceId: "my-whoop")
        return store
    }

    private func days(_ store: WhoopStore, _ key: String) async throws -> [String] {
        try await store.metricSeries(deviceId: "my-whoop", key: key, from: "2024-01-01", to: "2024-01-31").map(\.day)
    }

    func testABlankZoneOrStageIsNotZeroMinutes() async throws {
        let store = try await imported(cycles: 2)
        let zones = try await days(store, "hr_zones_all_min")
        XCTAssertEqual(zones, ["2024-01-03"])
        let nights = try await store.sleepSessions(deviceId: "my-whoop", from: 0, to: 4_000_000_000, limit: 10)
        let stages = try XCTUnwrap(nights.first?.stagesJSON)
        XCTAssertTrue(stages.contains("light") && !stages.contains("deep"), stages)
    }

    /// Stress says how far a day is from the wearer's usual.
    func testAFewNightsGiveNoStress() async throws {
        let few = try await days(imported(cycles: 3), "stress")
        XCTAssertEqual(few, [])
        let enough = try await days(imported(cycles: 4), "stress")
        XCTAssertEqual(enough.count, 4)
    }
}
