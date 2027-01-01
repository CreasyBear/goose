import XCTest
import GRDB
@testable import WhoopStore

/// What the store keeps of a tap, and for how long. What an Undo puts back is in `CoreUndoOpsTests`, on the same store.
final class UndoCopiesTests: XCTestCase {
    private let at: Int64 = 1_767_225_600_000
    private let reading = EcgReadingRow(id: "ecg_1", deviceId: "mg", wrist: "left", startTs: 1_000, endTs: 1_040, strapTerminalTs: 77,
                                        resultCode: 1, category: "sinusRhythm", averageHr: 62, variabilityRaw: nil, quality: 3,
                                        unreadableMask: 0, interruptions: 0, sampleCount: 4, missingSegments: 1, status: "completed")
    private let packets = [
        EcgReadingPacketRow(sequence: 3, strapSeconds: 10, strapSubseconds: 5, isPlaceholder: false, samples: [0, -1, 32_767, -32_768]),
        EcgReadingPacketRow(sequence: 4, strapSeconds: nil, strapSubseconds: nil, isPlaceholder: true, samples: []),
    ]

    private func answered(_ store: WhoopStore, _ question: String = "Late meal?") async throws {
        try await store.upsertJournal([JournalEntry(day: "2026-01-01", question: question, answeredYes: true, notes: nil)], deviceId: "noop-journal")
    }

    private func list(_ store: WhoopStore, at nowMs: Int64) async throws -> [UndoTap] {
        try await store.syncRead { db in try UndoCopies.list(db, nowMs: nowMs) }
    }

    private func copies(_ store: WhoopStore) async throws -> Int {
        try await store.syncRead { db in
            guard try db.tableExists("undoCopy") else { return 0 }
            return try Int.fetchOne(db, sql: "SELECT COUNT(*) FROM undoCopy") ?? 0
        }
    }

    /// A tap that found nothing to delete has nothing to undo. After a quarter of an hour the next tap takes the copies away.
    func testATapStandsForAQuarterOfAnHour() async throws {
        let store = try await WhoopStore.inMemory()
        try await answered(store)
        let none = try await store.deleteJournal(deviceId: "noop-journal", day: "2026-01-01", question: "Alcohol?", nowMs: at)
        XCTAssertNil(none)
        let nothingKept = try await copies(store)
        XCTAssertEqual(nothingKept, 0)

        let deleted = try await store.deleteJournal(deviceId: "noop-journal", day: "2026-01-01", question: "Late meal?", nowMs: at)
        let tap = try XCTUnwrap(deleted)
        let first = try await list(store, at: at), last = try await list(store, at: at + UndoTap.windowMs - 1)
        XCTAssertEqual(first, [tap])
        XCTAssertEqual(last, [tap])
        let over = try await list(store, at: at + UndoTap.windowMs), clockBack = try await list(store, at: at - 1)
        XCTAssertEqual(over, [])
        XCTAssertEqual(clockBack, [], "a tap of the future is no tap that can be undone")

        try await answered(store, "Alcohol?")
        let later = try await store.deleteJournal(deviceId: "noop-journal", day: "2026-01-01", question: "Alcohol?",
                                                  nowMs: at + UndoTap.windowMs)
        let left = try await copies(store), open = try await list(store, at: at + UndoTap.windowMs)
        XCTAssertEqual(left, 1, "the first one's copy is gone")
        XCTAssertEqual(open, [try XCTUnwrap(later)])
    }

    /// Every type a column can have comes back as it was, also a number that is whole and a trace of bytes.
    func testEveryCellComesBackAsItWas() async throws {
        let store = try await WhoopStore.inMemory()
        try await store.saveEcgReading(reading, packets: packets)
        func all() async throws -> [[DatabaseValue]] {
            try await store.syncRead { db in
                try ["ecgReading", "ecgReadingPacket"].flatMap { table in
                    try Row.fetchAll(db, sql: "SELECT * FROM \(table) ORDER BY 1, 2").map { Array($0.databaseValues) }
                }
            }
        }
        let before = try await all()
        let deleted = try await store.deleteEcgReading(id: "ecg_1", nowMs: at)
        let gone = try await all()
        XCTAssertEqual(gone, [])
        let id = try XCTUnwrap(deleted).id
        try await store.syncWrite { db in
            let kept = try XCTUnwrap(UndoCopies.kept(db, id))
            XCTAssertEqual(kept.copies.map(\.table).sorted(), ["ecgReading", "ecgReadingPacket", "ecgReadingPacket"])
            XCTAssertNil(try UndoCopies.inTheWay(db, of: kept, nowMs: 0))
            try UndoCopies.putBack(db, kept)
        }
        let after = try await all()
        XCTAssertEqual(after, before)
        let trace = try await store.ecgReadingPackets(id: "ecg_1")
        XCTAssertEqual(trace, packets)
    }

    /// Android keeps files of its own beside a reading. They stay for as long as the reading can come back, and after it did.
    func testThePhonesOwnFilesOfARecordingWaitForTheUndo() async throws {
        let store = try await WhoopStore.inMemory()
        try await store.saveEcgReading(reading, packets: packets)
        // The phone marked it and died before the core heard of it. It is deleted now, and can be undone from now on.
        let held = try await store.finishEcgDelete(id: "ecg_1", nowMs: at)
        XCTAssertEqual(held, .held)
        let rows = try await store.ecgReadings()
        XCTAssertEqual(rows, [])
        let last = try await store.finishEcgDelete(id: "ecg_1", nowMs: at + UndoTap.windowMs - 1)
        XCTAssertEqual(last, .held)

        let open = try await list(store, at: at)
        try await store.syncWrite { db in
            let kept = try XCTUnwrap(UndoCopies.kept(db, try XCTUnwrap(open.first).id))
            try UndoCopies.putBack(db, kept)
            try UndoCopies.forget(db, kept.tap.id)
        }
        for _ in 0..<2 {
            let back = try await store.finishEcgDelete(id: "ecg_1", nowMs: at + 1)
            XCTAssertEqual(back, .back, "also when the phone dies before it took its mark away")
        }
        let kept = try await store.ecgReadings()
        XCTAssertEqual(kept, [reading])

        _ = try await store.deleteEcgReading(id: "ecg_1", nowMs: at + 2)
        let again = try await store.finishEcgDelete(id: "ecg_1", nowMs: at + 3)
        XCTAssertEqual(again, .held)
        let gone = try await store.finishEcgDelete(id: "ecg_1", nowMs: at + 2 + UndoTap.windowMs)
        XCTAssertEqual(gone, .gone)
        let never = try await store.finishEcgDelete(id: "never saved", nowMs: at)
        XCTAssertEqual(never, .gone)
    }

    /// What was deleted is in no backup, so nothing from before a restore can be undone after it. The store itself keeps it.
    func testABackupHoldsNoCopies() async throws {
        let folder = FileManager.default.temporaryDirectory.appendingPathComponent("undo-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: folder) }
        let store = try await WhoopStore(path: folder.appendingPathComponent("live.sqlite").path)
        try await answered(store)
        _ = try await store.deleteJournal(deviceId: "noop-journal", day: "2026-01-01", question: "Late meal?")
        let whole = folder.appendingPathComponent("whole.sqlite").path, compact = folder.appendingPathComponent("compact.sqlite").path
        _ = try await store.writeBackupSnapshot(to: whole)
        _ = try await store.exportCompactedBackup(to: compact)
        for path in [whole, compact] {
            let file = try DatabaseQueue(path: path)
            let (hasCopies, isWhole) = try await file.read { db in
                (try db.tableExists("undoCopy"), try String.fetchOne(db, sql: "PRAGMA integrity_check"))
            }
            XCTAssertFalse(hasCopies, path)
            XCTAssertEqual(isWhole, "ok")
            try file.close()
        }
        let here = try await list(store, at: UndoTap.nowMs)
        XCTAssertEqual(here.map(\.kind), ["answer.deleted"])
    }

    /// Whoever deletes all data of a strap does not get a part of it back.
    func testDeletingAllDataForgetsTheCopies() async throws {
        let store = try await WhoopStore.inMemory()
        try await store.saveEcgReading(reading, packets: packets)
        _ = try await store.deleteEcgReading(id: "ecg_1", nowMs: at)
        try await store.deleteAllData(deviceId: "mg")
        let left = try await copies(store)
        XCTAssertEqual(left, 0)
    }

    /// A pass that read a night as deleted, and ends after the user brought it back, leaves the night and its day alone.
    func testAPassWritesNothingOverANightThatCameBack() async throws {
        let store = try await WhoopStore.inMemory(), owner = "my-whoop-noop"
        func day(_ day: String, charge: Double?) -> DailyMetric {
            DailyMetric(day: day, totalSleepMin: nil, efficiency: nil, deepMin: nil, remMin: nil, lightMin: nil, disturbances: nil,
                        restingHr: nil, avgHrv: nil, recovery: charge, strain: 40, exerciseCount: nil)
        }
        let days = ["2026-01-01", "2026-01-02"]
        try await store.persistComputedScores(dailyMetrics: days.map { day($0, charge: 60) },
                                              metricPoints: days.map { MetricPoint(day: $0, key: "sleep_performance", value: 80) },
                                              provenance: days.map { ScoreInputProvenanceRow(day: $0, key: "recovery", sourceId: "my-whoop") },
                                              deviceId: owner, from: days[0], to: days[1])
        let left = try await store.persistComputedScores(dailyMetrics: days.map { day($0, charge: nil) }, metricPoints: [], provenance: [],
                                                         deviceId: owner, from: days[0], to: days[1], replaceMetricKeys: ["sleep_performance"],
                                                         unless: { _ in ["2026-01-01"] })
        XCTAssertEqual(left, ["2026-01-01"])
        let charges = try await store.dailyMetrics(deviceId: owner, from: days[0], to: days[1])
        XCTAssertEqual(charges.map(\.recovery), [60, nil])
        let rests = try await store.metricSeries(deviceId: owner, key: "sleep_performance", from: days[0], to: days[1])
        XCTAssertEqual(rests.map(\.day), ["2026-01-01"])
        let sources = [try await store.scoreInputSource(deviceId: owner, day: days[0], key: "recovery"),
                       try await store.scoreInputSource(deviceId: owner, day: days[1], key: "recovery")]
        XCTAssertEqual(sources, ["my-whoop", nil])

        let nights = [(1_000, 5_000), (90_000, 95_000)].map {
            CachedSleepSession(startTs: $0.0, endTs: $0.1, efficiency: 1, restingHr: nil, avgHrv: nil, stagesJSON: nil)
        }
        _ = try await store.upsertSleepSessions(nights, deviceId: owner)
        try await store.reconcileDetectedSleep(deviceId: owner, wakeDays: ["a": 0..<86_400, "b": 86_400..<172_800], keeping: [],
                                               takenBack: { _ in [1_000..<5_000] })
        let found = try await store.sleepSessions(deviceId: owner, from: 0, to: 200_000, limit: 10)
        XCTAssertEqual(found.map(\.startTs), [1_000])
    }

    /// A live file-backed store defaults to wall time and prunes expired (>15m) Undo rows on reopen while keeping live ones.
    func testLiveStoreOpenPrunesExpiredCopiesUsingWallClock() async throws {
        let folder = FileManager.default.temporaryDirectory.appendingPathComponent("undo-live-open-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: folder) }
        let path = folder.appendingPathComponent("live.sqlite").path

        let store = try await WhoopStore(path: path)
        let wallBefore = UndoTap.nowMs
        XCTAssertGreaterThanOrEqual(store.clockNowMs(), wallBefore)
        try await answered(store, "Late meal?")
        try await answered(store, "Alcohol?")
        // At `activeAt` (10s before wall), `expiredAt` (15m + 5s before wall) still has 5s left, so both persist to disk;
        // on reopen at wall time (`>= wallBefore`), `expiredAt` has passed 15m and is pruned while `activeAt` survives.
        let expiredAt = wallBefore - UndoTap.windowMs - 5_000
        let activeAt = wallBefore - 10_000
        let rawExpired = try await store.deleteJournal(deviceId: "noop-journal", day: "2026-01-01", question: "Late meal?", nowMs: expiredAt)
        _ = try XCTUnwrap(rawExpired)
        let rawSurvivor = try await store.deleteJournal(deviceId: "noop-journal", day: "2026-01-01", question: "Alcohol?", nowMs: activeAt)
        let survivor = try XCTUnwrap(rawSurvivor)
        let persistedBeforeClose = try await copies(store)
        XCTAssertEqual(persistedBeforeClose, 2)
        try store.close()

        let reopened = try await WhoopStore(path: path)
        let afterReopenCopies = try await copies(reopened)
        XCTAssertEqual(afterReopenCopies, 1)
        let openList = try await list(reopened, at: reopened.clockNowMs())
        XCTAssertEqual(openList, [survivor])
    }

    /// A Sample store opened with a pinned `clockNowMs` preserves its Undo rows across close and reopen on the same file
    /// even when ambient wall time is days ahead, and prunes them once the trusted Sample clock advances past 15 minutes.
    func testPinnedSampleStoreClockSurvivesReopenDaysLaterAndPrunesAfterSampleWindow() async throws {
        final class ClockBox: @unchecked Sendable {
            var nowMs: Int64
            init(_ nowMs: Int64) { self.nowMs = nowMs }
        }
        let sampleNowMs: Int64 = 1_797_944_400_000 // Tue 22 Dec 2026, 21:00 AWST
        let clock = ClockBox(sampleNowMs)
        let folder = FileManager.default.temporaryDirectory.appendingPathComponent("undo-sample-open-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: folder) }
        let path = folder.appendingPathComponent("sample.sqlite").path

        let store = try await WhoopStore(path: path, clockNowMs: { clock.nowMs })
        let inodeBefore = (try FileManager.default.attributesOfItem(atPath: path)[.systemFileNumber] as? NSNumber)?.uint64Value
        try await answered(store, "Late meal?")
        let rawDeleted = try await store.deleteJournal(
            deviceId: "noop-journal",
            day: "2026-01-01",
            question: "Late meal?",
            nowMs: store.clockNowMs()
        )
        let deleted = try XCTUnwrap(rawDeleted)
        XCTAssertEqual(deleted.madeAtMs, sampleNowMs)
        XCTAssertEqual(deleted.endsAtMs, sampleNowMs + UndoTap.windowMs)
        try store.close()

        let reopened = try await WhoopStore(path: path, clockNowMs: { clock.nowMs })
        let inodeAfter = (try FileManager.default.attributesOfItem(atPath: path)[.systemFileNumber] as? NSNumber)?.uint64Value
        XCTAssertEqual(inodeAfter, inodeBefore)
        let survivedCount = try await copies(reopened)
        XCTAssertEqual(survivedCount, 1)
        let survivedList = try await list(reopened, at: reopened.clockNowMs())
        XCTAssertEqual(survivedList, [deleted])
        try reopened.close()

        clock.nowMs = sampleNowMs + UndoTap.windowMs
        let expired = try await WhoopStore(path: path, clockNowMs: { clock.nowMs })
        let prunedCount = try await copies(expired)
        XCTAssertEqual(prunedCount, 0)
        let prunedList = try await list(expired, at: expired.clockNowMs())
        XCTAssertEqual(prunedList, [])
    }

    /// Field-scoped `dailyMetric` and `metricSeries` copies preserve updated and `NULL` non-sleep columns on `putBack`
    /// while detecting post-delete edits to cleared sleep fields via `inTheWay`.
    func testFieldScopedDailyMetricCopyPreservesUpdatedAndNullColumnsAndDetectsConflicts() async throws {
        let store = try await WhoopStore.inMemory()
        _ = try await store.upsertDailyMetrics([
            DailyMetric(day: "2026-12-22", totalSleepMin: 460.0, efficiency: 0.91, deepMin: 90.0, remMin: 110.0,
                        lightMin: 260.0, disturbances: nil, restingHr: 50, avgHrv: 91.0, recovery: 82.0, strain: 60.0,
                        exerciseCount: 1, steps: nil),
        ], deviceId: "my-whoop")
        let tap = UndoTap(.night, .deleted, day: "2026-12-22", nowMs: at)
        let dailyKey = UndoCopies.key(["deviceId": "my-whoop".databaseValue, "day": "2026-12-22".databaseValue])

        try await store.syncWrite { db in
            try UndoCopies.changeWithCopies(db, tap, []) { record in
                try db.execute(
                    sql: """
                        UPDATE dailyMetric
                        SET totalSleepMin = NULL, efficiency = NULL, deepMin = NULL, remMin = NULL, lightMin = NULL
                        WHERE deviceId = 'my-whoop' AND day = '2026-12-22'
                        """
                )
                record(UndoCopies.Copy(
                    table: "dailyMetric",
                    key: dailyKey,
                    before: ["totalSleepMin": "r460.0", "efficiency": "r0.91", "deepMin": "r90.0", "remMin": "r110.0", "lightMin": "r260.0"],
                    after: ["totalSleepMin": "n", "efficiency": "n", "deepMin": "n", "remMin": "n", "lightMin": "n", "disturbances": "n", "sleepHrOnly": "n"],
                    isFigure: false
                ))
            }
        }

        // Updating `recovery` and clearing `restingHr` to `NULL` leaves `inTheWay` nil; overwriting `totalSleepMin` triggers `changedSince`.
        try await store.syncWrite { [at] db in
            try db.execute(sql: "UPDATE dailyMetric SET recovery = 83.0, restingHr = NULL, totalSleepMin = 480.0 WHERE deviceId = 'my-whoop' AND day = '2026-12-22'")
            let kept = try XCTUnwrap(UndoCopies.kept(db, tap.id))
            XCTAssertEqual(try UndoCopies.inTheWay(db, of: kept, nowMs: at + 1_000), .changedSince(tap, atMs: at + 1_000))

            try db.execute(sql: "UPDATE dailyMetric SET totalSleepMin = NULL WHERE deviceId = 'my-whoop' AND day = '2026-12-22'")
            XCTAssertNil(try UndoCopies.inTheWay(db, of: kept, nowMs: at + 1_000))
            try UndoCopies.putBack(db, kept)
        }

        let restoredRows = try await store.dailyMetrics(deviceId: "my-whoop", from: "2026-12-22", to: "2026-12-22")
        let restored = try XCTUnwrap(restoredRows.first)
        XCTAssertEqual(restored.totalSleepMin, 460.0)
        XCTAssertEqual(restored.efficiency, 0.91)
        XCTAssertEqual(restored.recovery, 83.0)
        XCTAssertNil(restored.restingHr)
        XCTAssertNil(restored.steps)
        XCTAssertNil(restored.disturbances)
    }
}
