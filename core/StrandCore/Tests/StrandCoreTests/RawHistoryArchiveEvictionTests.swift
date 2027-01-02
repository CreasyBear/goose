import XCTest
import StrandCore
import WhoopProtocol
import WhoopStore

/// The archive has a limit, and nothing in it ever gives way to stay below it. The strap has freed every record that
/// is there, so one that made room for another would be lost for good (STRAP-054). What does not fit stays on the
/// strap: the block is held, and the answer says why. This replaces the rule by which old and empty records were
/// thrown out of a full archive (#344).
final class RawHistoryArchiveEvictionTests: XCTestCase {
    private var folder: URL!

    override func setUpWithError() throws {
        folder = FileManager.default.temporaryDirectory.appendingPathComponent("full-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
    }

    override func tearDown() { try? FileManager.default.removeItem(at: folder) }

    private func le32(_ value: Int) -> [UInt8] { (0..<4).map { UInt8((value >> (8 * $0)) & 0xff) } }

    /// A whole WHOOP 5 record of a layout that nobody has mapped, of the size an MG was seen to send every second.
    /// With `filler` 0 its payload is all zero.
    private func record(_ number: Int, filler: UInt8) -> [UInt8] {
        var payload = [UInt8](repeating: filler, count: 1_573)
        payload.replaceSubrange(0..<10, with: [1, 2, 3, 4] + le32(1_780_000_000 + number) + [5, 6])
        return puffinCommandFrame(cmd: 0, seq: 99, payload: payload, type: 47)
    }

    private func end(trim: Int) -> [UInt8] {
        let inner = [UInt8(49), 0, 2] + le32(1_780_000_000) + [UInt8](repeating: 0, count: 6) + le32(trim) + [1, 2, 3, 4]
        let header: [UInt8] = [0xAA, 1, UInt8(inner.count + 4), 0, 1, 0]
        let crc = crc16Modbus(header)
        return header + [UInt8(truncatingIfNeeded: crc), UInt8(crc >> 8)] + inner + le32(Int(crc32(inner)))
    }

    /// A phone with `free` bytes left, and an archive that may take `own` bytes before that counts.
    private func archives(own: Int, free: Int) -> RawHistoryArchives {
        var limits = RawHistoryArchive.Limits()
        limits.ownBytes = own
        limits.spareBytes = 1_000_000
        limits.freeBytes = { _ in free }
        return RawHistoryArchives(root: folder, limits: limits)
    }

    private func bytesOnDisk(_ archive: RawHistoryArchive) throws -> Int {
        try archive.unreadableFiles().reduce(0) { try $0 + Data(contentsOf: $1).count }
    }

    /// A night of one empty record every second used to push out everything that was worth keeping, and then itself.
    func testAnEmptyRecordComesBackExactlyAndTakesAlmostNoRoom() throws {
        let archive = RawHistoryArchive(directory: folder)
        let empty = (0..<500).map { record($0, filler: 0) }
        XCTAssertTrue(RawHistoryArchive.hasZeroPayload(empty[0], family: .whoop5))
        var almost = empty[0]
        almost[almost.count - 5] = 1
        XCTAssertFalse(RawHistoryArchive.hasZeroPayload(almost, family: .whoop5), "one byte is something")
        try archive.keep(empty + [almost], trim: 1, family: .whoop5, clock: nil)
        XCTAssertEqual(archive.readAll().map(\.frame), empty + [almost])
        XCTAssertLessThan(try bytesOnDisk(archive), 500 * 300 + 4_000)
        try archive.keep(empty + [almost], trim: 1, family: .whoop5, clock: nil)
        XCTAssertEqual(archive.readAll().count, 501, "the same block again is not written twice")
    }

    /// The strap is told only about a block whose records are all kept. A phone without room holds the block, and what
    /// was kept before stays.
    @MainActor
    func testAPhoneWithoutRoomHoldsTheBlockAndLosesNothing() async throws {
        let store = try await WhoopStore(path: folder.appendingPathComponent("core.sqlite").path)
        var told: [UInt32] = []
        func sync(_ records: [[UInt8]], trim: Int, into archives: RawHistoryArchives) async -> HistoryBlockAnswer? {
            let backfiller = Backfiller(store: store, deviceId: "mg", ackTrim: { trim, _ in told.append(trim) },
                                        archives: archives)
            backfiller.begin(family: .whoop5)
            for record in records { _ = await backfiller.take(record) }
            let answer = await backfiller.take(end(trim: trim))
            XCTAssertEqual(backfiller.persistStalled, answer?.endData == nil)
            return answer
        }
        let first = [record(1, filler: 7), record(2, filler: 8)], second = [record(3, filler: 9), record(4, filler: 0)]
        let kept = archives(own: 8_000, free: 0).archive(for: "mg")

        let fits = await sync(first, trim: 1, into: archives(own: 8_000, free: 0))
        XCTAssertNotNil(fits?.endData)
        let refused = await sync(second, trim: 2, into: archives(own: 8_000, free: 1_000_000))
        XCTAssertEqual(refused?.heldBecause, .archiveFull)
        XCTAssertEqual(kept.readAll().map(\.frame), first, "half a block is not written either")
        let again = await sync(second, trim: 2, into: archives(own: 8_000, free: 50_000_000))
        XCTAssertNotNil(again?.endData, "there is room on the phone, so the limit of its own does not count")
        XCTAssertEqual(kept.readAll().map(\.frame), first + second)
        XCTAssertEqual(told, [1, 2])
    }
}
