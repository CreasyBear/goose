import Foundation
import GRDB
@testable import GooseBiohack
import Testing

// D35 (review of R6-01b-4a, round 2) R2-B1..R2-B4: each test fails if its fix is reverted.

/// R2-B1: a WAL file from a newer build whose frames are still in `-wal` (a crash before checkpoint) is refused, and the
/// refusal leaves both the main file and the `-wal` byte-identical (no checkpoint on close).
@Test func newerWalFileWithUncheckpointedFramesStaysByteIdentical() async throws {
    try await withScratch { dir in
        let live = dir.path("live.sqlite")
        let pool = try DatabasePool(path: live)
        try await pool.write { db in
            try db.execute(sql: "CREATE TABLE future_table (x INTEGER)")
            try db.execute(sql: "INSERT INTO future_table VALUES (1)")
            try db.execute(sql: "PRAGMA user_version = \(BiohackSchema.version + 1)")
        }
        // Copy main + -wal + -shm while the writer still holds them: the copy is what a crash leaves behind.
        let path = dir.path("future_wal.sqlite")
        for suffix in ["", "-wal", "-shm"] {
            try FileManager.default.copyItem(atPath: live + suffix, toPath: path + suffix)
        }
        try pool.close()
        let mainBefore = try Data(contentsOf: URL(fileURLWithPath: path))
        let walBefore = try Data(contentsOf: URL(fileURLWithPath: path + "-wal"))
        #expect(walBefore.count > 32)  // frames are really in the -wal
        #expect(throws: BiohackStoreError.unsupportedSchemaVersion(found: BiohackSchema.version + 1, supported: BiohackSchema.version)) {
            _ = try SqliteBiohackStore(path: path, zone: storeZone, clock: fixedClock)
        }
        #expect(try Data(contentsOf: URL(fileURLWithPath: path)) == mainBefore)
        #expect(try Data(contentsOf: URL(fileURLWithPath: path + "-wal")) == walBefore)
        // The data is still there for the newer build.
        let check = try DatabaseQueue(path: path)
        let f = try await scalars(check, ["version": "PRAGMA user_version", "rows": "SELECT COUNT(*) FROM future_table"])
        #expect(f["version"] == "\(BiohackSchema.version + 1)" && f["rows"] == "1")
        try check.close()
    }
}

/// R2-B2: another process holding the write lock makes the open fail at the ~2 s deadline (monotonic time). The old loop
/// retried 100 times behind a 5 s busy wait each; here the lock is released after 6 s, so that loop would have waited and
/// then opened instead of failing fast.
@Test func busyOpenGivesUpAtTheDeadline() async throws {
    try await withScratch { dir in
        let path = dir.path("locked.sqlite")
        try makeLegacyFile(path, version: 4)  // the open must upgrade, so it needs the write lock
        let wal = try DatabaseQueue(path: path)
        _ = try await wal.writeWithoutTransaction { db in try String.fetchOne(db, sql: "PRAGMA journal_mode = WAL") }
        try wal.close()
        final class Holder: @unchecked Sendable {  // SQLite's serialized mode makes the handle safe to share
            var db: OpaquePointer?
        }
        let holder = Holder()
        #expect(sqlite3_open(path, &holder.db) == SQLITE_OK)
        #expect(sqlite3_exec(holder.db, "BEGIN IMMEDIATE", nil, nil, nil) == SQLITE_OK)
        Thread.detachNewThread {
            Thread.sleep(forTimeInterval: 6)
            sqlite3_exec(holder.db, "ROLLBACK", nil, nil, nil)
            sqlite3_close(holder.db)
        }
        let clock = ContinuousClock()
        let start = clock.now
        var busy = false
        do {
            _ = try SqliteBiohackStore(path: path, zone: storeZone, clock: fixedClock)
        } catch BiohackStoreError.journalInUse {
            busy = true
        }
        let elapsed = clock.now - start
        #expect(busy)
        #expect(elapsed >= .milliseconds(1_500) && elapsed < .milliseconds(4_500), "open took \(elapsed)")
        #expect(sqlite3_exec(holder.db, "ROLLBACK", nil, nil, nil) == SQLITE_OK)
        // With the lock released, the same file opens and upgrades.
        let store = try SqliteBiohackStore(path: path, zone: storeZone, clock: fixedClock)
        let f = try await scalars(store.writer, ["version": "PRAGMA user_version"])
        #expect(f["version"] == "\(BiohackSchema.version)")
        try await store.close()
    }
}

/// R2-B3: an interrupted twin-state read throws, like every read that failed.
@Test func twinStateReadRethrowsAnInterrupt() async throws {
    let store = try SqliteBiohackStore(path: nil, zone: storeZone, clock: fixedClock)
    // A view that runs for seconds unless interrupted (bounded, so a regression fails instead of hanging).
    try await store.writer.write { db in
        try db.execute(sql: "DROP TABLE goose_twin_state")
        try db.execute(sql: """
            CREATE VIEW goose_twin_state AS WITH RECURSIVE c(x) AS (SELECT 1 UNION ALL SELECT x + 1 FROM c WHERE x < 30000000)
            SELECT 'k' AS state_key, 'p' AS payload_json FROM c WHERE x < 0
            """)
    }
    let read = Task { try await store.readTwinStateJson(key: "k") }
    let interrupter = Task {
        while !Task.isCancelled {
            store.interrupt()
            try? await Task.sleep(for: .milliseconds(5))
        }
    }
    let outcome = await read.result
    interrupter.cancel()
    var interrupted = false
    if case .failure(let error as DatabaseError) = outcome { interrupted = error.isInterruptionError }
    #expect(interrupted, "expected SQLITE_INTERRUPT to propagate, got \(outcome)")
}
