import XCTest
import GRDB
@testable import WhoopStore

final class MetrologyAndSnapshotGateTests: XCTestCase {
    private let v94 = "v94-rr-whoop5-sentinel"
    private let v95 = "v95-metrology-epochs"

    func testDeviceOriginClassifiesPersistedOwners() {
        for id in ["my-whoop", "whoop-123", "oura-ble-01", "polar-h10-123", "strap-123", "huami-123"] {
            XCTAssertEqual(DeviceOrigin.classify(id).kind, .physicalStrap, id)
        }
        for id in ["apple-health", "health-connect", "health-import", "oura-api", "oura-import",
                   "garmin-import", "fitbit-import", "xiaomi-band"] {
            let origin = DeviceOrigin.classify(id)
            XCTAssertEqual(origin.kind, .healthImport, id)
            XCTAssertEqual(origin.baseDeviceId, id)
        }
        for id in ["manual", "noop-journal", "noop-weight", "noop-mood", "unrecognized-owner"] {
            XCTAssertEqual(DeviceOrigin.classify(id).kind, .manual, id)
        }

        let computed = DeviceOrigin.computedId(for: "whoop-123")
        XCTAssertEqual(computed, "whoop-123-noop")
        XCTAssertEqual(DeviceOrigin.computedId(for: computed), computed)
        let origin = DeviceOrigin.classify(computed)
        XCTAssertEqual(origin.rawId, computed)
        XCTAssertEqual(origin.kind, .computedFromStrap)
        XCTAssertEqual(origin.baseDeviceId, "whoop-123")
        XCTAssertEqual(DeviceOrigin.physicalId(from: "whoop-123-noop-noop"), computed)
        XCTAssertEqual(DeviceOrigin.physicalId(from: "whoop-123"), "whoop-123")
    }

    func testEpochTransitionsAreDeduplicatedAndOrderedByEffectiveTime() async throws {
        let store = try await WhoopStore.inMemory()
        func record(_ label: String, _ ts: Int, kind: MetrologyEpochKind = .firmware,
                    deviceId: String = "whoop-123") async throws -> Bool {
            try await store.recordMetrologyEpochIfChanged(
                deviceId: deviceId, kind: kind, label: label, effectiveTs: ts, recordedAt: ts + 100
            )
        }
        let initial = try await record("50.40.0", 10)
        let duplicate = try await record(" 50.40.0\n", 15)
        let blank = try await record(" \n", 15)
        let update = try await record("50.41.1", 30)
        let replay = try await record("50.40.0", 10)
        let hardware = try await record("WHOOP 5", 20, kind: .hardware)
        let engine = try await record("engine-1", 20, kind: .engine)
        let otherDevice = try await record("50.40.0", 25, deviceId: "whoop-456")
        XCTAssertTrue(initial)
        XCTAssertFalse(duplicate)
        XCTAssertFalse(blank)
        XCTAssertTrue(update)
        XCTAssertFalse(replay)
        XCTAssertTrue(hardware)
        XCTAssertTrue(engine)
        XCTAssertTrue(otherDevice)

        let all = try await store.metrologyEpochs(deviceId: nil, from: nil, to: nil)
        XCTAssertEqual(all.map(\.effectiveTs), [10, 20, 20, 25, 30])
        XCTAssertNil(all.first?.previousLabel)
        let range = try await store.metrologyEpochs(deviceId: "whoop-123", from: 20, to: 30)
        XCTAssertEqual(range.map(\.kind), [.hardware, .engine, .firmware])
        XCTAssertEqual(range.map(\.label), ["WHOOP 5", "engine-1", "50.41.1"])
        XCTAssertEqual(range.last?.previousLabel, "50.40.0")
        XCTAssertEqual(range.last?.recordedAt, 130)

        try store.deviceRegistry.deleteAllData(deviceId: "whoop-123")
        let remaining = try await store.metrologyEpochs(deviceId: nil, from: nil, to: nil)
        XCTAssertEqual(remaining.map(\.deviceId), ["whoop-456"])
    }

    func testCompactedBackupReplacesDestinationWithExactSurvivors() async throws {
        let directory = try makeDirectory()
        defer { try? FileManager.default.removeItem(at: directory) }
        let live = directory.appendingPathComponent("live.sqlite")
        let backup = directory.appendingPathComponent("backup ' with spaces.sqlite")
        let temp = backup.appendingPathExtension("tmp")
        let store = try await WhoopStore(path: live.path)
        let goals = Data([1, 2, 3])
        _ = try await store.commitGoalPreferenceState(expected: nil, replacement: goals)
        try await store.syncWrite { db in
            try db.execute(sql: """
                CREATE TABLE samples (id INTEGER PRIMARY KEY, payload BLOB NOT NULL);
                WITH RECURSIVE ids(id) AS (VALUES (1) UNION ALL SELECT id + 1 FROM ids WHERE id < 500)
                INSERT INTO samples SELECT id, zeroblob(4096) FROM ids;
                DELETE FROM samples WHERE id % 5 <> 0;
                """)
        }
        try await store.checkpointWAL()
        try Data("previous destination".utf8).write(to: backup)
        try Data("stale staging file".utf8).write(to: temp)

        let backedUpGoals = try await store.exportCompactedBackup(to: backup.path)
        XCTAssertEqual(backedUpGoals, goals)
        XCTAssertFalse(FileManager.default.fileExists(atPath: temp.path))
        XCTAssertLessThan(try fileSize(backup), try fileSize(live))
        try inspect(backup) { db in
            XCTAssertEqual(try String.fetchAll(db, sql: "PRAGMA integrity_check"), ["ok"])
            XCTAssertEqual(try Int.fetchAll(db, sql: "SELECT id FROM samples ORDER BY id"),
                           Array(stride(from: 5, through: 500, by: 5)))
            XCTAssertEqual(try Int.fetchOne(db, sql: "SELECT count(*) FROM samples WHERE payload = zeroblob(4096)"), 100)
        }
    }

    func testCompactedBackupRejectsCorruptStagingFileWithoutReplacingDestination() async throws {
        let directory = try makeDirectory()
        defer { try? FileManager.default.removeItem(at: directory) }
        let backup = directory.appendingPathComponent("backup.sqlite")
        let temp = backup.appendingPathExtension("tmp")
        let previous = Data("previous destination".utf8)
        try previous.write(to: backup)
        let store = try await WhoopStore.inMemory()
        try await store.dbWriter.write { db in
            // Damage the staged copy after SQLite finishes VACUUM but before the verifier reads it.
            db.trace(options: .profile) { event in
                if case let .profile(statement, _) = event, statement.sql.hasPrefix("VACUUM INTO") {
                    do {
                        try Data("not a SQLite file".utf8).write(to: temp)
                    } catch {
                        XCTFail("Could not corrupt the staged snapshot: \(error)")
                    }
                }
            }
        }

        do {
            _ = try await store.exportCompactedBackup(to: backup.path)
            XCTFail("A corrupt staging file must not replace the destination")
        } catch let error as DatabaseError {
            XCTAssertEqual(error.resultCode, .SQLITE_NOTADB)
        }
        XCTAssertEqual(try Data(contentsOf: backup), previous)
        XCTAssertFalse(FileManager.default.fileExists(atPath: temp.path))
    }

    func testV94SnapshotPrecedesMigrationAndPrunesToTwoNewestValidCopies() async throws {
        let directory = try makeDirectory()
        defer { try? FileManager.default.removeItem(at: directory) }
        let live = directory.appendingPathComponent("live.sqlite")
        let snapshots = directory.appendingPathComponent(".goose-pre-migration")
        let fm = FileManager.default
        var lastNames: [String] = []
        for bpm in [61, 62, 63] {
            try createV94(at: live, bpm: bpm)
            let store = try await WhoopStore(path: live.path)
            let presentTables = try await store.tableNames()
            XCTAssertTrue(presentTables.contains("metrologyEpoch"))
            XCTAssertTrue(try store.appliedMigrationIdentifiers().contains(self.v95))
            let storedHr = try await store.hrSamples(deviceId: "my-whoop", from: 0, to: 10, limit: 10)
            XCTAssertEqual(storedHr.map(\.bpm), [bpm])

            let names = try fm.contentsOfDirectory(atPath: snapshots.path).sorted()
            XCTAssertEqual(names.count, min(bpm - 60, 2))
            XCTAssertTrue(names.allSatisfy { $0.hasPrefix("live.sqlite-pre-v94-") && $0.hasSuffix(".sqlite") })
            let added = try XCTUnwrap(names.first { !lastNames.contains($0) })
            try assertV94(snapshots.appendingPathComponent(added), bpm: bpm)
            lastNames = names
            try store.close()
            try fm.removeItem(at: live)

            if bpm == 62 {
                // A damaged newer copy must not bump out the last known-good predecessor.
                try Data("not a SQLite file".utf8).write(
                    to: snapshots.appendingPathComponent("live.sqlite-pre-v94-9999999999999999.sqlite")
                )
            }
        }
        try assertV94(snapshots.appendingPathComponent(lastNames[0]), bpm: 62)
        try assertV94(snapshots.appendingPathComponent(lastNames[1]), bpm: 63)
    }

    func testUnwritableSnapshotDirectoryStopsV95BeforeChangingV94() async throws {
        let directory = try makeDirectory()
        defer { try? FileManager.default.removeItem(at: directory) }
        let live = directory.appendingPathComponent("live.sqlite")
        let invalidDirectory = directory.appendingPathComponent("not-a-directory")
        try Data([0]).write(to: invalidDirectory)
        try createV94(at: live, bpm: 67)
        let identifiersBefore = try inspect(live) { try WhoopStore.makeMigrator().appliedIdentifiers($0) }

        do {
            _ = try await WhoopStore(path: live.path, preMigrationSnapshotDirectory: invalidDirectory.path)
            XCTFail("A required snapshot that cannot be written must block the migration")
        } catch {
            try assertV94(live, bpm: 67)
        }
        let identifiersAfter = try inspect(live) { try WhoopStore.makeMigrator().appliedIdentifiers($0) }
        XCTAssertEqual(identifiersAfter, identifiersBefore)
    }

    func testSnapshotGateSkipsNewCurrentAndInMemoryStores() async throws {
        let directory = try makeDirectory()
        defer { try? FileManager.default.removeItem(at: directory) }
        let live = directory.appendingPathComponent("live.sqlite")
        let invalidDirectory = directory.appendingPathComponent("not-a-directory")
        try Data([0]).write(to: invalidDirectory)
        for path in [live.path, live.path, ":memory:"] {
            let store = try await WhoopStore(path: path, preMigrationSnapshotDirectory: invalidDirectory.path)
            let epochs = try await store.metrologyEpochs(deviceId: nil, from: nil, to: nil)
            XCTAssertEqual(epochs, [])
            try store.close()
        }
    }

    func testMigrationFailurePreservesVerifiedPreMigrationSnapshotAndReadOnlyOpensCleanly() async throws {
        let directory = try makeDirectory()
        defer { try? FileManager.default.removeItem(at: directory) }
        let live = directory.appendingPathComponent("live.sqlite")
        let snapshots = directory.appendingPathComponent(".goose-pre-migration")
        try createV94(at: live, bpm: 69)

        struct ForcedMigrationError: Error {}
        var failingMigrator = DatabaseMigrator()
        let baseMigrator = WhoopStore.makeMigrator()
        // Re-register v94 idempotently by inspecting applied identifiers, then append a failing v95 migration.
        let applied = try inspect(live) { try baseMigrator.appliedIdentifiers($0) }
        for id in applied {
            failingMigrator.registerMigration(id) { _ in }
        }
        failingMigrator.registerMigration("v95-forced-failure") { db in
            try db.execute(sql: "UPDATE hrSample SET bpm = 111")
            throw ForcedMigrationError()
        }

        let pool = try DatabasePool(path: live.path)
        defer { try? pool.close() }
        XCTAssertThrowsError(
            try WhoopStore.migrateOnOpen(pool, at: live.path, snapshotDirectory: snapshots.path, migrator: failingMigrator)
        ) { error in
            XCTAssertTrue(error is ForcedMigrationError)
        }
        try pool.close()

        // Live DB must roll back the partial v95 write and keep v94 state intact.
        try assertV94(live, bpm: 69)

        // Pre-migration snapshot must exist, pass PRAGMA integrity_check, and preserve v94 state.
        let names = try FileManager.default.contentsOfDirectory(atPath: snapshots.path)
        XCTAssertEqual(names.count, 1)
        let snapshotURL = snapshots.appendingPathComponent(try XCTUnwrap(names.first))
        try assertV94(snapshotURL, bpm: 69)

        // Read-only open on a migrated DB must succeed without creating any snapshot or lock error.
        let roInput = directory.appendingPathComponent("readonly.sqlite")
        let migrated = try await WhoopStore(path: roInput.path)
        try await migrated.recordEvent(deviceId: "my-whoop", ts: 10, kind: "test", payloadJSON: "{}")
        try await migrated.checkpointWAL()
        try migrated.close()

        let readOnlyStore = try WhoopStore.readOnly(path: roInput.path)
        let tables = try await readOnlyStore.tableNames()
        XCTAssertTrue(tables.contains("hrSample"))
        try readOnlyStore.close()
    }

    private func createV94(at url: URL, bpm: Int) throws {
        let pool = try DatabasePool(path: url.path)
        try WhoopStore.makeMigrator().migrate(pool, upTo: v94)
        try pool.write { db in
            try db.execute(sql: "INSERT INTO hrSample (deviceId, ts, bpm) VALUES ('my-whoop', 1, ?)", arguments: [bpm])
        }
        try pool.close()
    }

    private func assertV94(_ url: URL, bpm: Int) throws {
        try inspect(url) { db in
            let ids = try WhoopStore.makeMigrator().appliedIdentifiers(db)
            XCTAssertTrue(ids.contains(v94))
            XCTAssertFalse(ids.contains(v95))
            XCTAssertFalse(try db.tableExists("metrologyEpoch"))
            XCTAssertEqual(try String.fetchAll(db, sql: "PRAGMA integrity_check"), ["ok"])
            XCTAssertEqual(try Int.fetchOne(db, sql: "SELECT bpm FROM hrSample"), bpm)
        }
    }

    private func inspect<T>(_ url: URL, _ read: (Database) throws -> T) throws -> T {
        var config = Configuration()
        config.readonly = true
        return try DatabaseQueue(path: url.path, configuration: config).read(read)
    }

    private func makeDirectory() throws -> URL {
        let directory = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        return directory
    }

    private func fileSize(_ url: URL) throws -> Int {
        try XCTUnwrap(url.resourceValues(forKeys: [.fileSizeKey]).fileSize)
    }
}
