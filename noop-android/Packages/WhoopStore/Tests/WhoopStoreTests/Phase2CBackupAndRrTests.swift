import XCTest
import GRDB
import WhoopProtocol
@testable import WhoopStore

final class Phase2CBackupAndRrTests: XCTestCase {
    func testChunkedWriteBackupSnapshotProducesValidCopy() async throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent("whoop-p2c-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: dir) }

        let srcPath = dir.appendingPathComponent("live.sqlite").path
        let store = try await WhoopStore(path: srcPath)
        let samples = (0..<120).map { HRSample(ts: 1_750_000_000 + $0, bpm: 60 + ($0 % 20)) }
        _ = try await store.insert(Streams(hr: samples), deviceId: "my-whoop", clock: .strapClockRaw)

        let snapPath = dir.appendingPathComponent("snapshot.sqlite").path
        _ = try await store.writeBackupSnapshot(to: snapPath, pagesPerStep: 2, stepYieldMs: 1)

        XCTAssertNil(DatabaseIntegrity.quickCheckFailure(atPath: snapPath))
        let restored = try await WhoopStore(path: snapPath)
        let readBack = try await restored.hrSamples(deviceId: "my-whoop", from: 1_750_000_000,
                                                    to: 1_750_001_000, limit: 200)
        XCTAssertEqual(readBack.count, samples.count)
    }

    func testChunkedBackupBoundedExitUnderExclusiveLock() throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent("whoop-p2c-lock-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: dir) }

        let srcPath = dir.appendingPathComponent("locked.sqlite").path
        let dstPath = dir.appendingPathComponent("dst.sqlite").path
        var lockDB: OpaquePointer?
        XCTAssertEqual(sqlite3_open_v2(srcPath, &lockDB, SQLITE_OPEN_READWRITE | SQLITE_OPEN_CREATE, nil), SQLITE_OK)
        defer { sqlite3_close(lockDB) }
        XCTAssertEqual(sqlite3_exec(lockDB, "PRAGMA journal_mode=DELETE; CREATE TABLE t(x INTEGER); INSERT INTO t VALUES (1);", nil, nil, nil), SQLITE_OK)
        XCTAssertEqual(sqlite3_exec(lockDB, "BEGIN EXCLUSIVE; INSERT INTO t VALUES (2);", nil, nil, nil), SQLITE_OK)

        var srcRO: OpaquePointer?
        var dstRW: OpaquePointer?
        XCTAssertEqual(sqlite3_open_v2(srcPath, &srcRO, SQLITE_OPEN_READONLY, nil), SQLITE_OK)
        XCTAssertEqual(sqlite3_open_v2(dstPath, &dstRW, SQLITE_OPEN_READWRITE | SQLITE_OPEN_CREATE, nil), SQLITE_OK)
        defer { sqlite3_close(srcRO); sqlite3_close(dstRW) }

        let backup = try XCTUnwrap(sqlite3_backup_init(dstRW, "main", srcRO, "main"))
        var consecutiveBusy = 0
        var step: Int32 = SQLITE_OK
        repeat {
            step = sqlite3_backup_step(backup, WhoopStore.backupPagesPerStep)
            if step == SQLITE_OK {
                consecutiveBusy = 0
            } else if step == SQLITE_BUSY || step == SQLITE_LOCKED {
                consecutiveBusy += 1
                if consecutiveBusy >= 5 { break }
                sqlite3_sleep(1)
            }
        } while step == SQLITE_OK || step == SQLITE_BUSY || step == SQLITE_LOCKED
        _ = sqlite3_backup_finish(backup)
        XCTAssertEqual(consecutiveBusy, 5)
        XCTAssertTrue(step == SQLITE_BUSY || step == SQLITE_LOCKED)
        XCTAssertEqual(sqlite3_exec(lockDB, "COMMIT;", nil, nil, nil), SQLITE_OK)
    }

    func testRrIntervalsSkipsOuraCteForWhoopAndPreservesOuraSelection() async throws {
        let store = try await WhoopStore.inMemory()
        let registry = DeviceRegistryStore(dbQueue: store.registryWriter)
        try registry.add(PairedDevice(id: "w5", brand: "WHOOP", model: "WHOOP 5.0",
                                      peripheralId: "AA:00:00:00:00:05", sourceKind: .historyBLE,
                                      capabilities: [], status: .active, addedAt: 1, lastSeenAt: 1))
        try registry.add(PairedDevice(id: "oura", brand: "Oura", model: "Gen 3",
                                      peripheralId: "AA:00:00:00:00:09", sourceKind: .historyBLE,
                                      capabilities: [], status: .paired, addedAt: 1, lastSeenAt: 1))

        let ts = 1_750_003_200
        _ = try await store.insert(Streams(rr: [
            RRInterval(ts: ts + 1, rrMs: 810, srcChannel: .whoop5Historical, transport: .whoopHistorical),
            RRInterval(ts: ts + 2, rrMs: 815, srcChannel: .whoop5Historical, transport: .whoopHistorical),
            RRInterval(ts: ts + 3, rrMs: 900, srcChannel: .spo2Ibi),
        ]), deviceId: "w5", clock: .strapClockRaw)

        let w5Policy = try await store.registryWriter.read { db in
            try WhoopStore.rrReadPolicy(db: db, deviceId: "w5")
        }
        XCTAssertTrue(w5Policy.whoop5)
        XCTAssertFalse(w5Policy.isOuraCandidate)

        let w5Read = try await store.rrIntervals(deviceId: "w5", from: ts, to: ts + 10, limit: 50)
        XCTAssertEqual(w5Read.map(\.rrMs), [810, 815])

        var ouraRows: [RRInterval] = []
        for i in 0..<6 { ouraRows.append(RRInterval(ts: ts + i, rrMs: 1000 + i, srcChannel: .ibiAmplitude)) }
        for i in 0..<2 { ouraRows.append(RRInterval(ts: ts + i, rrMs: 900 + i, srcChannel: .greenQuality)) }
        _ = try await store.insert(Streams(rr: ouraRows), deviceId: "oura", clock: .strapClockRaw)

        let ouraPolicy = try await store.registryWriter.read { db in
            try WhoopStore.rrReadPolicy(db: db, deviceId: "oura")
        }
        XCTAssertFalse(ouraPolicy.whoop5)
        XCTAssertTrue(ouraPolicy.isOuraCandidate)

        let ouraRead = try await store.rrIntervals(deviceId: "oura", from: ts, to: ts + 10, limit: 50)
        XCTAssertEqual(ouraRead.map(\.rrMs), Array(1000...1005))
    }

    func testV18AuxUnpackStrictMatchesRoundTripWithoutRepacking() {
        let sample = V18AuxSample(ts: 42, hrQualityFlags: 1, opticalBaselineA: 120, opticalBaselineB: 340)
        let blob = V18AuxCodec.pack(sample)
        XCTAssertEqual(V18AuxCodec.unpackStrict(blob, ts: 42), sample)
        XCTAssertEqual(V18AuxCodec.unpackStrict(Data(), ts: 42), V18AuxSample(ts: 42))
        XCTAssertNil(V18AuxCodec.unpackStrict(Data([2, 8, 16, 0, 0, 0]), ts: 42))
        XCTAssertNil(V18AuxCodec.unpackStrict(blob + Data([0]), ts: 42))
    }
}
