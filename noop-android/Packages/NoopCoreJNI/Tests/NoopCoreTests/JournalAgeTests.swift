import Foundation
import GooseBiohack
import GRDB
@testable import NoopCore
import XCTest

final class JournalAgeTests: XCTestCase {
    func testInspectionFailureNeverLooksLikePermissionToOpen() async throws {
        let folder = try CoreV3TestSupport.makeScratchDir("journal_age")
        defer { try? FileManager.default.removeItem(at: folder) }
        let file = folder.appendingPathComponent("journal.sqlite")
        func inspect() async throws -> [String: Any] {
            try await CoreV3TestSupport.call("biohack.journalIsOlder", ["dbPath": file.path])
        }
        let missing = try await inspect()
        XCTAssertEqual(missing["inspected"] as? Bool, true)
        XCTAssertEqual(missing["isOlder"] as? Bool, false)
        XCTAssertFalse(FileManager.default.fileExists(atPath: file.path))

        let damage = Data(repeating: 0x41, count: 4096)
        try damage.write(to: file)
        let damaged = try await inspect()
        XCTAssertNil(damaged["isOlder"])
        XCTAssertEqual((damaged["hold"] as? [String: Any])?["title"] as? String, "Journal damaged")
        XCTAssertEqual(try Data(contentsOf: file), damage)
        try FileManager.default.removeItem(at: file)

        var db: OpaquePointer?
        XCTAssertEqual(sqlite3_open(file.path, &db), SQLITE_OK)
        defer { sqlite3_close(db) }
        XCTAssertEqual(sqlite3_exec(db, "PRAGMA journal_mode=DELETE; PRAGMA user_version=5", nil, nil, nil), SQLITE_OK)
        let bytes = try Data(contentsOf: file)
        XCTAssertEqual(sqlite3_exec(db, "BEGIN EXCLUSIVE", nil, nil, nil), SQLITE_OK)
        let locked = try await inspect()
        XCTAssertNil(locked["isOlder"])
        XCTAssertEqual((locked["hold"] as? [String: Any])?["title"] as? String, "Journal in use")
        XCTAssertEqual(sqlite3_exec(db, "ROLLBACK", nil, nil, nil), SQLITE_OK)
        let older = try await inspect()
        XCTAssertEqual(older["inspected"] as? Bool, true)
        XCTAssertEqual(older["isOlder"] as? Bool, true)
        XCTAssertEqual(try Data(contentsOf: file), bytes)
        XCTAssertFalse(FileManager.default.fileExists(atPath: folder.appendingPathComponent(".goose-pre-migration").path))

        XCTAssertEqual(sqlite3_exec(db, "PRAGMA user_version=\(BiohackSchema.version)", nil, nil, nil), SQLITE_OK)
        let current = try await inspect()
        XCTAssertEqual(current["inspected"] as? Bool, true)
        XCTAssertEqual(current["isOlder"] as? Bool, false)
    }
}
