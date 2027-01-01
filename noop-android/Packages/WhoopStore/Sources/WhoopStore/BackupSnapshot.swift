import Foundation
import GRDB
#if canImport(Darwin)
import Darwin
#elseif canImport(Android)
import Android
#else
import Glibc
#endif

extension WhoopStore {
    /// Pages copied per `sqlite3_backup_step` during snapshot export to pace I/O and yield CPU
    /// between chunks across multi-hundred-MB stores.
    public static let backupPagesPerStep: CInt = 1_000
    /// Yield duration (ms) between backup chunks when more pages remain.
    public static let backupStepYieldMs: CInt = 10

    /// Copies one committed SQLite snapshot, including WAL data, into a fresh standalone file. Goal
    /// settings are read from that exact copy so the archive's database and settings cannot disagree.
    /// The caller owns the destination and must keep it outside the live store's paths.
    ///
    /// Runs outside the store actor: copying a large history must not hold the collector's normal
    /// store executor. GRDB's `DatabasePool.backup(to:pagesPerStep:progress:)` runs inside a
    /// `BEGIN DEFERRED` WAL reader snapshot on one pool reader connection (`maximumReaderCount = 2`):
    /// concurrent writers continue appending to the WAL while chunked `sqlite3_backup_step` yields
    /// CPU/I/O between steps, though WAL checkpoints cannot advance past this reader's snapshot mark
    /// until the backup completes. Busy/locked errors are bounded by the store's `busyMode` timeout.
    public nonisolated func writeBackupSnapshot(
        to path: String,
        pagesPerStep: CInt = WhoopStore.backupPagesPerStep,
        stepYieldMs: CInt = WhoopStore.backupStepYieldMs
    ) async throws -> Data? {
        let clampedPages = max(CInt(1), pagesPerStep)
        let clampedYield = max(CInt(0), stepYieldMs)
        let destination = try DatabaseQueue(path: path)
        try dbWriter.backup(to: destination, pagesPerStep: clampedPages) { progress in
            if !progress.isCompleted && clampedYield > 0 {
                sqlite3_sleep(clampedYield)
            }
        }
        try UndoCopies.leaveOut(destination)
        let goals = try await destination.read { db in
            try Data.fetchOne(db, sql: "SELECT payload FROM goalPreferenceState WHERE id = 1")
        }
        try destination.close()
        return goals
    }

    /// Publishes a verified standalone copy with free pages removed and returns its goal settings.
    /// Unlike the incremental backup, VACUUM holds the writer connection for the copy. The caller
    /// must reserve both the destination and its `.tmp` sibling outside the live store's paths.
    public nonisolated func exportCompactedBackup(to path: String) async throws -> Data? {
        try Self.publishVacuumSnapshot(from: dbWriter, to: path) { db in
            guard try db.tableExists("goalPreferenceState") else { return nil }
            return try Data.fetchOne(db, sql: "SELECT payload FROM goalPreferenceState WHERE id = 1")
        }
    }

    static func createVerifiedVacuumSnapshot(from sourcePool: DatabasePool, to destinationPath: String) throws {
        try publishVacuumSnapshot(from: sourcePool, to: destinationPath) { _ in }
    }

    static func createPreMigrationSnapshot(
        from pool: DatabasePool, at path: String, priorCount: Int, directory: String?
    ) throws {
        let fm = FileManager.default
        let database = URL(fileURLWithPath: path)
        let directory = directory.map { URL(fileURLWithPath: $0, isDirectory: true) }
            ?? database.deletingLastPathComponent().appendingPathComponent(".goose-pre-migration", isDirectory: true)
        do {
            try fm.createDirectory(at: directory, withIntermediateDirectories: true)
        } catch {
            throw CoreStoreError.snapshotFailed(
                "Could not prepare pre-migration snapshot directory at \(directory.path): \(error)"
            )
        }

        let prefix = "\(database.lastPathComponent)-pre-v"
        var stamp = Int64(Date().timeIntervalSince1970 * 1_000_000)
        var destination = directory.appendingPathComponent("\(prefix)\(priorCount)-\(stamp).sqlite")
        while fm.fileExists(atPath: destination.path) {
            stamp += 1
            destination = directory.appendingPathComponent("\(prefix)\(priorCount)-\(stamp).sqlite")
        }
        do {
            try createVerifiedVacuumSnapshot(from: pool, to: destination.path)
        } catch let typed as CoreStoreError {
            if case .snapshotFailed = typed { throw typed }
            throw CoreStoreError.snapshotFailed("Pre-migration snapshot failed at \(destination.path): \(typed)")
        } catch {
            throw CoreStoreError.snapshotFailed("Pre-migration snapshot failed at \(destination.path): \(error)")
        }

        // Rotate older snapshots only after the new snapshot and its parent directory are durable on disk.
        // Separate proven corruption from uncertain I/O (e.g. permission denied or lock contention): stop pruning
        // immediately on uncertainty so a readable predecessor is never unlinked (`DC-DUR-025`).
        guard let entries = try? fm.contentsOfDirectory(at: directory, includingPropertiesForKeys: [.isRegularFileKey]) else {
            return
        }
        let older = entries
            .compactMap { file -> (file: URL, stamp: Int64)? in
                let name = file.lastPathComponent
                guard name != destination.lastPathComponent, name.hasPrefix(prefix), name.hasSuffix(".sqlite"),
                      (try? file.resourceValues(forKeys: [.isRegularFileKey]).isRegularFile) == true else { return nil }
                let parts = name.dropFirst(prefix.count).dropLast(".sqlite".count).split(separator: "-")
                guard parts.count == 2, Int(parts[0]) != nil, let stamp = Int64(parts[1]) else { return nil }
                return (file, stamp)
            }
            .sorted { $0.stamp > $1.stamp }
        var keptPredecessor = false
        var removedAny = false
        for (file, _) in older {
            switch inspectPredecessorSnapshot(at: file.path) {
            case .verified:
                if !keptPredecessor {
                    keptPredecessor = true
                } else {
                    try? fm.removeItem(at: file)
                    removedAny = true
                }
            case .provenCorrupt:
                try? fm.removeItem(at: file)
                removedAny = true
            case .uncertainIO:
                // Stop pruning on any uncertain I/O opening or reading a predecessor snapshot.
                if removedAny {
                    try? syncDirectory(at: directory.path)
                }
                return
            }
        }
        if removedAny {
            try? syncDirectory(at: directory.path)
        }
    }

    private enum SnapshotError: Error {
        case integrityCheckFailed([String])
    }

    private enum PredecessorHealth {
        case verified
        case provenCorrupt
        case uncertainIO(any Error)
    }

    private static func inspectPredecessorSnapshot(at path: String) -> PredecessorHealth {
        do {
            try readVerifiedSnapshot(at: path) { _ in }
            return .verified
        } catch is SnapshotError {
            return .provenCorrupt
        } catch let dbError as DatabaseError {
            switch dbError.resultCode {
            case .SQLITE_CORRUPT, .SQLITE_NOTADB, .SQLITE_FORMAT:
                return .provenCorrupt
            default:
                return .uncertainIO(dbError)
            }
        } catch {
            return .uncertainIO(error)
        }
    }

    @inline(__always)
    private static func closeDescriptor(_ fd: Int32) {
        #if canImport(Darwin)
        _ = Darwin.close(fd)
        #elseif canImport(Android)
        _ = Android.close(fd)
        #else
        _ = Glibc.close(fd)
        #endif
    }

    private static func syncDescriptor(_ fd: Int32, path: String) throws {
        #if canImport(Darwin)
        if fcntl(fd, F_FULLFSYNC) == 0 { return }
        #endif
        guard fsync(fd) == 0 else {
            throw NSError(domain: NSPOSIXErrorDomain, code: Int(errno), userInfo: [NSFilePathErrorKey: path])
        }
    }

    private static func syncRegularFile(at path: String) throws {
        let fd = open(path, O_RDONLY)
        guard fd >= 0 else {
            throw NSError(domain: NSPOSIXErrorDomain, code: Int(errno), userInfo: [NSFilePathErrorKey: path])
        }
        defer { closeDescriptor(fd) }
        try syncDescriptor(fd, path: path)
    }

    private static func syncDirectory(at path: String) throws {
        let fd = open(path, O_RDONLY)
        guard fd >= 0 else {
            throw NSError(domain: NSPOSIXErrorDomain, code: Int(errno), userInfo: [NSFilePathErrorKey: path])
        }
        defer { closeDescriptor(fd) }
        try syncDescriptor(fd, path: path)
    }

    private static func publishVacuumSnapshot<T>(
        from writer: any DatabaseWriter, to destinationPath: String, read: (Database) throws -> T
    ) throws -> T {
        let destinationURL = URL(fileURLWithPath: destinationPath)
        let destination = destinationURL.path
        let parentDirectory = destinationURL.deletingLastPathComponent().path
        let temporary = destination + ".tmp"
        if unlink(temporary) != 0 && errno != ENOENT {
            throw NSError(domain: NSPOSIXErrorDomain, code: Int(errno), userInfo: [NSFilePathErrorKey: temporary])
        }
        defer { _ = unlink(temporary) }

        try writer.writeWithoutTransaction { db in
            try db.execute(sql: "VACUUM INTO ?", arguments: [temporary])
        }
        let copy = try DatabaseQueue(path: temporary)
        try UndoCopies.leaveOut(copy)
        try copy.close()
        let result = try readVerifiedSnapshot(at: temporary, read)
        try syncRegularFile(at: temporary)
        guard rename(temporary, destination) == 0 else {
            throw NSError(domain: NSPOSIXErrorDomain, code: Int(errno), userInfo: [NSFilePathErrorKey: destination])
        }
        try syncDirectory(at: parentDirectory)
        return result
    }

    private static func readVerifiedSnapshot<T>(
        at path: String, _ read: (Database) throws -> T
    ) throws -> T {
        var config = Configuration()
        config.readonly = true
        let snapshot = try DatabaseQueue(path: path, configuration: config)
        return try snapshot.read { db in
            let integrity = try String.fetchAll(db, sql: "PRAGMA integrity_check")
            guard integrity == ["ok"] else { throw SnapshotError.integrityCheckFailed(integrity) }
            return try read(db)
        }
    }
}
