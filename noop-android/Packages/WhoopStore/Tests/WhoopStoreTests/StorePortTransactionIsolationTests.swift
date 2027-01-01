import Foundation
import GRDB
import XCTest
@testable import WhoopStore

/// Focused synthetic regression coverage for `WhoopStore` `StorePortTransactions` atomic rollback
/// and writer-isolation admission enforcement under mid-transaction SQLite failures.
final class StorePortTransactionIsolationTests: XCTestCase {

    private func withScratchDirectory<T>(_ body: (URL) async throws -> T) async throws -> T {
        let dir = FileManager.default.temporaryDirectory
            .appendingPathComponent("whoopstore-storeport-tx-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: dir) }
        return try await body(dir)
    }

    func testMidBatchTriggerFailuresRollBackEarlierRowsDemotionsAndRevisionBumps() async throws {
        try await withScratchDirectory { dir in
            let store = try await WhoopStore(path: dir.appendingPathComponent("storeport-rollback.sqlite").path)

            // Seed one active paired device so `markHostWrite` and active-demotion rollback are observable.
            let seeded = try await store.applyPairedDeviceRegistryChangeDurably(
                .upsert(
                    WhoopStore.StorePortPairedDeviceRecord(
                        id: "strap-active",
                        brand: "WHOOP",
                        model: "5.0",
                        nickname: "Primary",
                        peripheralId: "AA:11",
                        sourceKind: "ble",
                        capabilities: "[]",
                        status: "active",
                        addedAt: 100,
                        lastSeenAt: 100
                    )
                )
            )
            XCTAssertTrue(seeded)

            // 1. If upserting a new `status: "active"` device fails mid-transaction after demoting `strap-active`,
            //    the entire durable transaction rolls back and `strap-active` remains `active`.
            try await store.syncWrite { db in
                try db.execute(sql: """
                    CREATE TRIGGER fail_incoming_active_device BEFORE INSERT ON pairedDevice
                    WHEN NEW.id = 'strap-fail'
                    BEGIN SELECT RAISE(ABORT, 'synthetic pairedDevice insert failure'); END;
                    CREATE TRIGGER fail_second_daily_row BEFORE INSERT ON dailyMetric
                    WHEN NEW.day = '2026-08-11'
                    BEGIN SELECT RAISE(ABORT, 'synthetic second dailyMetric failure'); END;
                    CREATE TRIGGER fail_second_workout_row BEFORE INSERT ON workout
                    WHEN NEW.sport = 'fail-sport'
                    BEGIN SELECT RAISE(ABORT, 'synthetic second workout failure'); END;
                    """)
            }

            do {
                _ = try await store.applyPairedDeviceRegistryChangeDurably(
                    .upsert(
                        WhoopStore.StorePortPairedDeviceRecord(
                            id: "strap-fail",
                            brand: "WHOOP",
                            model: "5.0",
                            nickname: nil,
                            peripheralId: "BB:22",
                            sourceKind: "ble",
                            capabilities: "[]",
                            status: "active",
                            addedAt: 200,
                            lastSeenAt: 200
                        )
                    )
                )
                XCTFail("Expected trigger failure on strap-fail upsert")
            } catch let error as CoreStoreError {
                XCTAssertNotEqual(error, .unavailable("Writer isolated"))
            }
            XCTAssertEqual(try store.deviceRegistry.activeDeviceId(), "strap-active")
            XCTAssertFalse(store.isWriterIsolated, "clean durable rollback must restore PRAGMAs without isolating writer")

            // 2. Mid-batch `upsertStorePortDailyMetricsTransaction` failure rolls back earlier rows and `analysisInputRevision`.
            let day10Epoch = 1_754_784_000 // 2026-08-10T00:00:00Z
            let day11Epoch = 1_754_870_400 // 2026-08-11T00:00:00Z
            let revBefore = try await store.analysisInputRevision(
                deviceId: "strap-active",
                from: day10Epoch,
                to: day11Epoch + 86_399
            )
            let seqBefore = try await store.sensorWriteSeq()

            let emptyMetric = { (dayIso: String, epoch: Int) in
                WhoopStore.StorePortDailyMetricWrite(
                    deviceId: "strap-active", dayIso: dayIso, utcMidnightEpochSeconds: epoch,
                    totalSleepMin: 420, efficiency: 0.9, deepMin: 80, remMin: 95, lightMin: 245,
                    disturbances: 2, restingHr: 50, avgHrv: 68, recovery: 81, strain: 12.4,
                    exerciseCount: 1, spo2Pct: 97, skinTempDevC: 0.1, respRateBpm: 14.2, steps: 8_000,
                    activeKcalEst: 450, spo2Red: nil, spo2Ir: nil, avgSdnn: nil, skinTempC: nil, sleepHrOnly: false
                )
            }
            do {
                _ = try await store.upsertStorePortDailyMetricsTransaction([
                    emptyMetric("2026-08-10", day10Epoch),
                    emptyMetric("2026-08-11", day11Epoch),
                ])
                XCTFail("Expected trigger failure on second dailyMetric row")
            } catch is CoreStoreError { }

            let persistedDays = try await store.dailyMetrics(
                deviceId: "strap-active",
                from: "2026-08-10",
                to: "2026-08-11"
            )
            XCTAssertTrue(persistedDays.isEmpty, "first dailyMetric row must roll back when second row aborts")
            let revAfterDailyAbort = try await store.analysisInputRevision(
                deviceId: "strap-active",
                from: day10Epoch,
                to: day11Epoch + 86_399
            )
            XCTAssertEqual(revAfterDailyAbort, revBefore)

            // 3. Mid-batch `upsertStorePortWorkoutsTransaction` failure rolls back earlier workout rows and `sensorWriteSeq`.
            do {
                _ = try await store.upsertStorePortWorkoutsTransaction([
                    WhoopStore.StorePortWorkoutWrite(
                        deviceId: "strap-active", startTs: 1_000, endTs: 1_600, sport: "run", source: "manual",
                        durationS: 600, energyKcal: 120, avgHr: 145, maxHr: 168, strain: 9.2, distanceM: 2_000,
                        zonesJSON: nil, notes: "Should roll back", routePolyline: "poly", steps: 1_800
                    ),
                    WhoopStore.StorePortWorkoutWrite(
                        deviceId: "strap-active", startTs: 2_000, endTs: 2_600, sport: "fail-sport", source: "manual",
                        durationS: 600, energyKcal: 100, avgHr: 135, maxHr: 155, strain: 7.0, distanceM: nil,
                        zonesJSON: nil, notes: nil, routePolyline: nil, steps: nil
                    ),
                ])
                XCTFail("Expected trigger failure on second workout row")
            } catch is CoreStoreError { }

            let persistedWorkouts = try await store.workouts(deviceId: "strap-active", from: 0, to: 5_000, limit: 10)
            XCTAssertTrue(persistedWorkouts.isEmpty, "first workout row must roll back when second row aborts")
            let seqAfterWorkoutAbort = try await store.sensorWriteSeq()
            XCTAssertEqual(seqAfterWorkoutAbort, seqBefore)
            try store.close()
        }
    }

    func testDurablePragmaResetFailureIsolatesWriterAndBlocksSubsequentStorePortWrites() async throws {
        try await withScratchDirectory { dir in
            let store = try await WhoopStore(path: dir.appendingPathComponent("storeport-isolation.sqlite").path)

            struct SyntheticPragmaResetError: Error {}
            store.setDurableResetHookForTesting { _ in
                throw SyntheticPragmaResetError()
            }
            defer { store.setDurableResetHookForTesting(nil) }

            // The durable transaction itself committed before PRAGMA restoration failed, so its return value is preserved
            // while the writer connection is isolated from subsequent writes (`DC-DUR-724`).
            let changed = try await store.applyPairedDeviceRegistryChangeDurably(
                .upsert(
                    WhoopStore.StorePortPairedDeviceRecord(
                        id: "strap-isolated",
                        brand: "WHOOP",
                        model: "5.0",
                        nickname: nil,
                        peripheralId: "CC:33",
                        sourceKind: "ble",
                        capabilities: "[]",
                        status: "active",
                        addedAt: 100,
                        lastSeenAt: 100
                    )
                )
            )
            XCTAssertTrue(changed)
            XCTAssertTrue(store.isWriterIsolated)
            XCTAssertNotNil(store.lastMaintenanceFailure)

            // Subsequent durable and WAL `StorePort` writes must fail admission with `.unavailable`.
            do {
                _ = try await store.setStorePortDayOwnerTransaction(
                    dayIso: "2026-08-20",
                    deviceId: "strap-isolated",
                    locked: true
                )
                XCTFail("Expected isolated writer to reject setStorePortDayOwnerTransaction")
            } catch let error as CoreStoreError {
                if case .unavailable = error {
                    // expected
                } else {
                    XCTFail("Expected CoreStoreError.unavailable, got \(error)")
                }
            }

            do {
                _ = try await store.promotePairedDeviceDurably(
                    id: "strap-isolated",
                    pin: "CC:33",
                    commitEpochSeconds: 200
                )
                XCTFail("Expected isolated writer to reject promotePairedDeviceDurably")
            } catch let error as CoreStoreError {
                if case .unavailable = error {
                    // expected
                } else {
                    XCTFail("Expected CoreStoreError.unavailable, got \(error)")
                }
            }
            try store.close()
        }
    }
}
