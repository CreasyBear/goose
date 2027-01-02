import Foundation
import GRDB
import XCTest
import StrandCore
import WhoopStore
@testable import NoopCore

@MainActor
final class CoreGoalBackupTests: XCTestCase {
    private func directory() throws -> URL {
        let url = FileManager.default.temporaryDirectory.appendingPathComponent("goal-backup-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: url, withIntermediateDirectories: true)
        return url
    }

    private func preferences() throws -> GoalPreferenceImage {
        let image = GoalPreferenceImage()
        let date = Date(timeIntervalSince1970: 1_790_000_000)
        image.set(Data(#"[{"id":"g1","kind":"consistency","title":"Regular training"}]"#.utf8), forKey: "ai.goals")
        image.set(Data(#"[{"id":"p1","metric":"workouts","period":"week","target":3,"parentGoalId":"g1","status":"paused","pauseIntervals":[{"reason":"travel"}],"targetHistory":[{"fromDay":"2026-09-01","target":2},{"fromDay":"2026-10-01","target":3}],"futureField":"keep"}]"#.utf8),
                  forKey: "goals.period")
        image.set(Data(#"[{"goalId":"p1","periodStart":"2026-10-05","target":3,"value":3,"outcome":"achieved"}]"#.utf8),
                  forKey: "goals.period.results")
        image.set(["bytes": Data([0, 255]), "date": date], forKey: "goals.future")
        image.set([1, 7], forKey: "training.restWeekdays")
        image.set(9_000, forKey: "momentum.stepGoal")
        return image
    }

    nonisolated private static func injectDeletedFixture(at path: String, token: String) throws {
        let queue = try DatabaseQueue(path: path)
        defer { try? queue.close() }
        try queue.writeWithoutTransaction { db in
            try db.execute(sql: "PRAGMA secure_delete = OFF")
            try db.inTransaction {
                try db.execute(sql: "CREATE TABLE deletedFixture (payload BLOB)")
                try db.execute(sql: "INSERT INTO deletedFixture VALUES (?)", arguments: [
                    Data(String(repeating: token, count: 2_200).utf8)
                ])
                return .commit
            }
            try db.execute(sql: "DELETE FROM deletedFixture")
            _ = try Row.fetchAll(db, sql: "PRAGMA wal_checkpoint(TRUNCATE)")
        }
        try queue.close()
    }

    func testAndroidExportCarriesAppleReadableGoalsFromTheSameDatabaseSnapshot() async throws {
        let dir = try directory()
        defer { try? FileManager.default.removeItem(at: dir) }
        let path = dir.appendingPathComponent("source.sqlite").path
        var store = try await WhoopStore(path: path)
        let image = try preferences()
        let committed = try await store.commitGoalPreferenceState(expected: nil, replacement: image.serialized())
        XCTAssertTrue(committed)
        let token = "SYNTHETIC-DELETED-PAYLOAD-56971"
        let marker = Data(token.utf8)
        try store.close()
        try Self.injectDeletedFixture(at: path, token: token)
        store = try await WhoopStore(path: path, pruneUndoOnOpen: false)
        defer { try? store.close() }
        let raw = dir.appendingPathComponent("uncompacted.sqlite")
        _ = try await store.writeBackupSnapshot(to: raw.path)
        XCTAssertNotNil(try Data(contentsOf: raw).range(of: marker), "online backup must reproduce the leaked bytes")
        let archive = dir.appendingPathComponent("test.noopbak")
        let exported = await CoreBackup.export(store: store, dbPath: path, to: archive.path,
            scratch: dir.path, appVersion: "test", appBuild: "1")
        XCTAssertEqual(exported, .done)
        let appleImage = GoalPreferenceImage()
        let target = dir.appendingPathComponent("apple.sqlite")
        let outcome = BackupArchive.restore(from: archive, toDatabaseAt: target.path, scratchRoot: dir,
            prepareStagedDatabase: { database, _ in
                XCTAssertNil(try Data(contentsOf: database).range(of: marker))
                var configuration = Configuration()
                configuration.readonly = true
                try DatabaseQueue(path: database.path, configuration: configuration).read { db in
                    XCTAssertEqual(try String.fetchAll(db, sql: "PRAGMA integrity_check"), ["ok"])
                    XCTAssertEqual(try Int.fetchOne(db, sql: "PRAGMA freelist_count"), 0)
                }
            },
            applySettings: { data in
                guard let goals = BackupSettings.decode(data)[GoalBackupBundle.settingsKey] as? String else {
                    return XCTFail("the export must carry the Apple goal settings entry")
                }
                GoalBackupBundle.apply(goals, to: appleImage)
            })
        guard case .imported = outcome else { return XCTFail("restore failed: \(outcome)") }
        XCTAssertEqual(GoalBackupBundle.encode(from: appleImage), GoalBackupBundle.encode(from: image))
        let restored = try await WhoopStore(path: target.path)
        let stored = try await restored.goalPreferenceState()
        let copied = try GoalPreferenceImage(serialized: stored)
        XCTAssertEqual(GoalBackupBundle.encode(from: copied), GoalBackupBundle.encode(from: appleImage))
    }

    func testAppleSettingsOverrideAnOlderDatabaseImageAndPreserveGoalHistory() async throws {
        let dir = try directory()
        defer { try? FileManager.default.removeItem(at: dir) }
        let path = dir.appendingPathComponent("apple-source.sqlite").path
        let source = try await WhoopStore(path: path)
        let stale = GoalPreferenceImage(["momentum.stepGoal": 1_000])
        _ = try await source.commitGoalPreferenceState(expected: nil, replacement: stale.serialized())
        try await source.checkpointWAL()
        let image = try preferences()
        let bundle = try XCTUnwrap(GoalBackupBundle.encode(from: image))
        let archive = dir.appendingPathComponent("apple.noopbak")
        try BackupArchive.writeVerified(dbURL: URL(fileURLWithPath: path), to: archive,
            settingsJSON: BackupSettings.encode([GoalBackupBundle.settingsKey: bundle]),
            manifestJSON: BackupArchive.manifestJSON(appVersion: "test", appBuild: "1", platform: "ios"), scratchRoot: dir)
        let originalArchive = try Data(contentsOf: archive)
        let target = dir.appendingPathComponent("android.sqlite").path
        XCTAssertEqual(CoreBackup.restore(from: archive.path, toDatabaseAt: target, scratch: dir.path), .imported)
        let restored = try await WhoopStore(path: target)
        let stored = try await restored.goalPreferenceState()
        let recovered = try GoalPreferenceImage(serialized: stored)
        XCTAssertEqual(GoalBackupBundle.encode(from: recovered), bundle)
        let periodsData = try XCTUnwrap(recovered.data(forKey: "goals.period"))
        let periods = try XCTUnwrap(JSONSerialization.jsonObject(with: periodsData) as? [[String: Any]])
        XCTAssertEqual(periods.first?["status"] as? String, "paused")
        XCTAssertEqual((periods.first?["pauseIntervals"] as? [[String: Any]])?.first?["reason"] as? String, "travel")
        XCTAssertEqual((periods.first?["targetHistory"] as? [[String: Any]])?.count, 2)
        XCTAssertEqual(periods.first?["futureField"] as? String, "keep")
        let resultsData = try XCTUnwrap(recovered.data(forKey: "goals.period.results"))
        let results = try XCTUnwrap(JSONSerialization.jsonObject(with: resultsData) as? [[String: Any]])
        XCTAssertEqual(results.first?["outcome"] as? String, "achieved")
        XCTAssertEqual(try Data(contentsOf: archive), originalArchive, "preparation must not mutate the picked archive")
    }

    func testPreparationFailureKeepsDestinationAndPickedBackupUntouched() async throws {
        let dir = try directory()
        defer { try? FileManager.default.removeItem(at: dir) }
        let sourcePath = dir.appendingPathComponent("bad-goals.sqlite").path
        let source = try await WhoopStore(path: sourcePath)
        _ = try await source.commitGoalPreferenceState(expected: nil, replacement: Data("invalid image".utf8))
        try await source.checkpointWAL()
        let archive = dir.appendingPathComponent("bad.noopbak")
        let rejected = await CoreBackup.export(store: source, dbPath: sourcePath, to: archive.path,
            scratch: dir.path, appVersion: "test", appBuild: "1")
        guard case .failed = rejected else { return XCTFail("malformed goal state exported: \(rejected)") }
        XCTAssertFalse(FileManager.default.fileExists(atPath: archive.path))
        let bundle = try XCTUnwrap(GoalBackupBundle.encode(from: preferences()))
        try BackupArchive.writeVerified(dbURL: URL(fileURLWithPath: sourcePath), to: archive,
            settingsJSON: BackupSettings.encode([GoalBackupBundle.settingsKey: bundle]),
            manifestJSON: BackupArchive.manifestJSON(appVersion: "test", appBuild: "1", platform: "ios"), scratchRoot: dir)
        let target = dir.appendingPathComponent("live.sqlite").path
        let live = try await WhoopStore(path: target)
        _ = try await live.commitGoalPreferenceState(expected: nil, replacement: preferences().serialized())
        try await live.checkpointWAL()
        let originalLive = try Data(contentsOf: URL(fileURLWithPath: target))
        let originalArchive = try Data(contentsOf: archive)
        let result = CoreBackup.restore(from: archive.path, toDatabaseAt: target, scratch: dir.path)
        XCTAssertEqual(result, .failed("importFailed"))
        XCTAssertEqual(try Data(contentsOf: URL(fileURLWithPath: target)), originalLive)
        XCTAssertEqual(try Data(contentsOf: archive), originalArchive)
    }

    func testBackupSnapshotKeepsItsGoalImageWhenTheLiveStoreChanges() async throws {
        let dir = try directory()
        defer { try? FileManager.default.removeItem(at: dir) }
        let store = try await WhoopStore(path: dir.appendingPathComponent("live.sqlite").path)
        let first = try preferences().serialized()
        _ = try await store.commitGoalPreferenceState(expected: nil, replacement: first)
        let path = dir.appendingPathComponent("snapshot.sqlite").path
        let captured = try await store.writeBackupSnapshot(to: path)
        let changed = GoalPreferenceImage(["momentum.stepGoal": 20_000])
        _ = try await store.commitGoalPreferenceState(expected: first, replacement: changed.serialized())
        let snapshot = try WhoopStore.readOnly(path: path)
        let copied = try await snapshot.goalPreferenceState()
        XCTAssertEqual(copied, captured)
        XCTAssertEqual(copied, first)
        let live = try await store.goalPreferenceState()
        XCTAssertNotEqual(live, copied)
    }

    func testLegacySQLiteRestoreFoldsInWalWithoutChangingPickedMainFile() async throws {
        let dir = try directory()
        defer { try? FileManager.default.removeItem(at: dir) }
        let sourcePath = dir.appendingPathComponent("legacy.sqlite").path
        let source = try await WhoopStore(path: sourcePath)
        let image = try preferences()
        _ = try await source.commitGoalPreferenceState(expected: nil, replacement: image.serialized())
        XCTAssertTrue(FileManager.default.fileExists(atPath: sourcePath + "-wal"))
        let original = try Data(contentsOf: URL(fileURLWithPath: sourcePath))
        let target = dir.appendingPathComponent("restored.sqlite").path
        XCTAssertEqual(CoreBackup.restore(from: sourcePath, toDatabaseAt: target, scratch: dir.path), .imported)
        let restored = try await WhoopStore(path: target)
        let recovered = try GoalPreferenceImage(serialized: await restored.goalPreferenceState())
        XCTAssertEqual(GoalBackupBundle.encode(from: recovered), GoalBackupBundle.encode(from: image))
        XCTAssertEqual(try Data(contentsOf: URL(fileURLWithPath: sourcePath)), original)
    }
}
