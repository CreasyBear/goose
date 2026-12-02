import Foundation
import GRDB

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
        let goals = try await destination.read { db in
            try Data.fetchOne(db, sql: "SELECT payload FROM goalPreferenceState WHERE id = 1")
        }
        try destination.close()
        return goals
    }
}
