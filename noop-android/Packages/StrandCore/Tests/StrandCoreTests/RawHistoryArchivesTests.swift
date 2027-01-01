import XCTest
import StrandCore
import WhoopProtocol
import WhoopStore

/// What one strap sent is never filed under another, and an updated app reads each archive once.
final class RawHistoryArchivesTests: XCTestCase {
    /// Three real WHOOP 4.0 records of one second each.
    private let records = [
        "aa50000c2f190013390000140d2b6a4075010068a2010032fdbcfd98fdd3fdccfd47ffb00366064f073e06c103d3016cffa2fc87fa2ffae5fdbe03140675060c0510012dff1bfec0018f3c500500010068dc8f44",
        "aa50000c2f190014390000150d2b6a487001003ab301008dfd6afdaffda9fdaffd68fddbfb0dfc09fd77fe89fe62febffec9fe91ff0bff81ff5fff3e00d600790078ff3dff4bff801d553c5005010000d7c016b3",
        "aa50000c2f190015390000160d2b6a586b01006d8f0100a3ff94ffc4ffbcffbeff22004a009400cb0048005d006b004400d700130115013301f20088001d0031ffd9fe5eff75ff0048933c50050001008bdf2c2c",
    ]

    func testEachArchiveIsReadOnceForAVersionAndUnderItsOwnStrap() async throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent("archives-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: root) }
        let store = try await WhoopStore(path: root.appendingPathComponent("core.sqlite").path)
        let archives = RawHistoryArchives(root: root)
        // The build that wrote these lines could not read this layout, and this one can. Written with this build's
        // `archive` they would count as records whose time is wrong, and those are not read again.
        func write(_ record: String, into folder: URL) throws {
            try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
            try Data(#"{"capturedAtMs":1790000000000,"trim":1,"family":"whoop4","frameHex":"\#(record)"}\#n"#.utf8)
                .write(to: folder.appendingPathComponent(RawHistoryArchive.fileName))
        }
        // An id with signs that no folder may have, and a file from the days of one archive for every strap.
        try write(records[0], into: archives.directory(for: "strap/one?"))
        try write(records[1], into: archives.directory(for: "two"))
        try write(records[2], into: root)
        XCTAssertEqual(try Set(archives.straps().map(\.deviceId)), ["strap/one?", "two"])
        func rows(_ strap: String) async throws -> Int {
            try await store.gravitySamples(deviceId: strap, from: 0, to: Int.max, limit: 10).count
        }

        let first = try await archives.replay(into: store, by: "1", whoops: ["strap/one?", "two"], active: "two")
        XCTAssertEqual(first.rows, 2)
        let one = try await rows("strap/one?"), two = try await rows("two")
        XCTAssertEqual([one, two], [1, 1], "the old file does not say whose its record is, so it waits")
        XCTAssertTrue(try archives.unread(by: "1", whoops: ["strap/one?", "two"], active: "two").isEmpty)

        // With one WHOOP the old file can only be from that one, whatever is active.
        let second = try await archives.replay(into: store, by: "1", whoops: ["two"], active: "ring")
        XCTAssertEqual(second.rows, 1)
        let both = try await rows("two")
        XCTAssertEqual(both, 2)
        XCTAssertEqual(try archives.unread(by: "2", whoops: ["two"], active: "two").count, 3, "a new version reads them again")
    }
}
