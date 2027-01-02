import XCTest
import GRDB
@testable import WhoopStore

/// The commit of the history cursor is the last one before the strap is told that it may free a block. It has to
/// reach the disk, and it must not leave the store slower for everyone else.
final class HistoryCursorDurabilityTests: XCTestCase {
    private func temporaryStore() async throws -> (store: WhoopStore, folder: URL) {
        let folder = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString, isDirectory: true)
        try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
        return (try await WhoopStore(path: folder.appendingPathComponent("whoop.sqlite").path), folder)
    }

    func testOnlyTheDurableWriteIsFullySynced() async throws {
        let (store, folder) = try await temporaryStore()
        defer { try? FileManager.default.removeItem(at: folder) }
        let before = try await store.writerSyncSettings()
        XCTAssertEqual(before, [1, 0])
        try await store.durableWrite { db in
            XCTAssertEqual(try Int.fetchOne(db, sql: "PRAGMA synchronous"), 2)
        }
        let afterCommit = try await store.writerSyncSettings()
        XCTAssertEqual(afterCommit, [1, 0])
        struct Refused: Error {}
        do {
            try await store.durableWrite { _ -> Void in throw Refused() }
            XCTFail("a failed write must say so: the caller holds the acknowledgement on it")
        } catch is Refused {}
        let afterRollback = try await store.writerSyncSettings()
        XCTAssertEqual(afterRollback, [1, 0])
    }

    /// SQLite syncs nothing for a commit that changed nothing. A strap without a flash cursor sends the same value
    /// with every block, and the rows of each block wait for this commit.
    func testTheSameCursorIsWrittenAgain() async throws {
        let (store, folder) = try await temporaryStore()
        defer { try? FileManager.default.removeItem(at: folder) }
        try await store.setCursor(WhoopStore.strapTrimCursor, 0xFFFF_FFFF)
        let firstRow = try await store.strapTrimCursorRowID()
        let first = try XCTUnwrap(firstRow)
        try await store.setCursor(WhoopStore.strapTrimCursor, 0xFFFF_FFFF)
        let secondRow = try await store.strapTrimCursorRowID()
        XCTAssertNotEqual(secondRow, first)
        let value = try await store.cursor(WhoopStore.strapTrimCursor)
        XCTAssertEqual(value, 0xFFFF_FFFF)
    }
}

private extension WhoopStore {
    /// `synchronous` (1 is NORMAL, 2 is FULL) and `fullfsync`, as the store's one writer has them.
    func writerSyncSettings() throws -> [Int?] {
        try dbWriter.writeWithoutTransaction { db in
            [try Int.fetchOne(db, sql: "PRAGMA synchronous"), try Int.fetchOne(db, sql: "PRAGMA fullfsync")]
        }
    }

    func strapTrimCursorRowID() throws -> Int64? {
        try dbWriter.writeWithoutTransaction { db in
            try Int64.fetchOne(db, sql: "SELECT rowid FROM cursors WHERE name = ?", arguments: [WhoopStore.strapTrimCursor])
        }
    }
}
