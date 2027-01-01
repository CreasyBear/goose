import Foundation
import WhoopStore
import XCTest

final class PreparedImportAnalysisTests: XCTestCase {
    func testWorkoutMergeAdvancesOnlyTheChangedDayAndPreservesManualRowsOnReplay() async throws {
        let directory = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: directory) }
        let store = try await WhoopStore(path: directory.appendingPathComponent("core.sqlite").path)
        defer { try? store.close() }
        let device = "my-whoop"
        let start = 1_709_370_000
        func run(at time: Int, source: String) -> WorkoutRow {
            WorkoutRow(startTs: time, endTs: time + 3_600, sport: "Running", source: source,
                       durationS: 3_600, energyKcal: nil, avgHr: nil, maxHr: nil, strain: nil, distanceM: nil,
                       zonesJSON: nil, notes: source == "manual" ? "Track session" : nil, steps: nil)
        }
        let manual = run(at: start, source: "manual")
        let collision = run(at: start, source: "whoop")
        let newRun = run(at: start + 86_400, source: "whoop")
        _ = try await store.upsertWorkouts([manual], deviceId: device)

        func prepare(_ rows: [WorkoutRow]) async throws -> URL {
            let file = directory.appendingPathComponent(UUID().uuidString + ".sqlite")
            let staging = try await WhoopStore(path: file.path)
            _ = try await staging.upsertWorkouts(rows, deviceId: device)
            try staging.close()
            return file
        }
        func revision(_ row: WorkoutRow) async throws -> AnalysisInputRevision {
            try await store.analysisInputRevision(deviceId: device, from: row.startTs, to: row.endTs)
        }

        let original = try await revision(manual)
        let protectedOnly = try await prepare([collision])
        let protectedChanges = try await store.mergePreparedImportDatabase(at: protectedOnly)
        let protectedRevision = try await revision(manual)
        XCTAssertEqual(protectedChanges, 0)
        XCTAssertEqual(protectedRevision, original)

        let mixed = try await prepare([collision, newRun])
        let before = try await revision(newRun)
        let changes = try await store.mergePreparedImportDatabase(at: mixed)
        let after = try await revision(newRun)
        let manualAfterMerge = try await revision(manual)
        XCTAssertEqual(changes, 1)
        XCTAssertGreaterThan(after.inputRevision, before.inputRevision)
        XCTAssertEqual(manualAfterMerge, original)

        let replay = try await store.mergePreparedImportDatabase(at: mixed)
        let replayRevision = try await revision(newRun)
        let manualAfterReplay = try await revision(manual)
        let stored = try await store.workouts(deviceId: device, from: start, to: newRun.endTs, limit: 10)
        XCTAssertEqual(replay, 0)
        XCTAssertEqual(replayRevision, after)
        XCTAssertEqual(manualAfterReplay, original)
        XCTAssertEqual(stored, [manual, newRun])
    }

    func testDailyImportsAdvanceEachSourcesAnalysisRevisionOnlyOnChange() async throws {
        let directory = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: directory) }
        let store = try await WhoopStore(path: directory.appendingPathComponent("core.sqlite").path)
        defer { try? store.close() }

        // Both sources cover the same UTC day. The second import must invalidate its own inputs.
        let midnight = 1_704_067_200 // 2024-01-01 UTC
        for source in ["my-whoop", "apple-health"] {
            let prepared = directory.appendingPathComponent("\(source).sqlite")
            let staging = try await WhoopStore(path: prepared.path)
            let row = DailyMetric(
                day: "2024-01-01", totalSleepMin: nil, efficiency: nil, deepMin: nil, remMin: nil,
                lightMin: nil, disturbances: nil, restingHr: 52, avgHrv: source == "my-whoop" ? 39 : nil,
                recovery: nil, strain: nil, exerciseCount: nil, avgSdnn: source == "apple-health" ? 55 : nil
            )
            _ = try await staging.upsertDailyMetrics([row], deviceId: source)
            try staging.close()

            let before = try await store.sensorWriteSeq()
            let changed = try await store.mergePreparedImportDatabase(at: prepared)
            let revision = try await store.analysisInputRevision(deviceId: source, from: midnight, to: midnight)
            let change = try await store.analysisInputChange(after: before)
            XCTAssertEqual(changed, 1)
            XCTAssertGreaterThan(revision.inputRevision, before)
            XCTAssertNotEqual(change, .none)

            let beforeReplay = try await store.sensorWriteSeq()
            let replayed = try await store.mergePreparedImportDatabase(at: prepared)
            let replayChange = try await store.analysisInputChange(after: beforeReplay)
            XCTAssertEqual(replayed, 0)
            XCTAssertEqual(replayChange, .none)
        }
    }
}
