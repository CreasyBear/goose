import XCTest
import StrandCore
import WhoopProtocol
import WhoopStore

/// Once the strap is told that a block arrived it may free it. Until then every record of the block has to be on
/// the phone, whatever its time says (STRAP-054) and however an earlier write ended (STRAP-055).
@MainActor
final class HistoryKeptBeforeAckTests: XCTestCase {
    private final class CountingStore: BackfillStoreWriting {
        private(set) var hr = 0
        private(set) var gravity = 0
        func insert(_ streams: Streams, deviceId: String, clock: WriteClock) async throws
            -> (hr: Int, rr: Int, events: Int, battery: Int,
                spo2: Int, skinTemp: Int, resp: Int, gravity: Int) {
            hr += streams.hr.count
            gravity += streams.gravity.count
            return (streams.hr.count, 0, 0, 0, 0, 0, 0, streams.gravity.count)
        }
        #if canImport(Compression)
        func enqueueRawBatch(_ meta: RawBatchMeta, frames: [[UInt8]]) async throws {}
        #endif
        func setCursor(_ name: String, _ value: Int) async throws {}
        func cursor(_ name: String) async throws -> Int? { nil }
    }

    private func temporaryFolder() -> URL {
        URL(fileURLWithPath: NSTemporaryDirectory())
            .appendingPathComponent("noop-kept-\(UUID().uuidString)", isDirectory: true)
    }

    // MARK: - Frames

    private let v18 = "aa01740001003fb12f1280733d8401b69f266a66460066025a0265020000000000007b0a8d656463ff0012163cf6a439bf2924fd3ed763fe3e3200aa000000000000000000f7000901f10b0007010c020c00000000000000000000000000000000000000000000000100656f1e1e0000009d61a7c00000003e862817"
    private let v26 = "aa015000010035412f1a80ad418401f0a3266aae470100c3c5050068faccfa8dfb46fc8bfd4cfebafedafe6dff56ffd5fffbff37ff6afce5f9d7f8dffa5efc98fddbfe5afe84fe15ff5cff405fb33c50080101006cb67c17"
    private let v25 = "aa50000c2f190013390000140d2b6a4075010068a2010032fdbcfd98fdd3fdccfd47ffb00366064f073e06c103d3016cffa2fc87fa2ffae5fdbe03140675060c0510012dff1bfec0018f3c500500010068dc8f44"

    private func bytes(_ hex: String) -> [UInt8] {
        stride(from: 0, to: hex.count, by: 2).map {
            let at = hex.index(hex.startIndex, offsetBy: $0)
            return UInt8(hex[at..<hex.index(at, offsetBy: 2)], radix: 16)!
        }
    }

    private func le32(_ value: Int) -> [UInt8] { (0..<4).map { UInt8((value >> (8 * $0)) & 0xff) } }

    /// A whole WHOOP 5 record that says another time: the four bytes at 15, and a checksum that fits them.
    private func whoop5Record(_ hex: String, saying unix: Int) -> [UInt8] {
        var frame = bytes(hex)
        frame.replaceSubrange(15..<19, with: le32(unix))
        frame.replaceSubrange((frame.count - 4)..., with: le32(Int(crc32(Array(frame[8..<(frame.count - 4)])))))
        return frame
    }

    private func ecgRecord(saying unix: Int) -> [UInt8] {
        var inner = [UInt8](repeating: 0, count: Whoop5Ecg.r16InnerLength)
        inner[0] = Whoop5Ecg.storedRecordType
        inner[1] = Whoop5Ecg.r16Revision
        inner.replaceSubrange(7..<11, with: le32(unix))
        inner[24] = 0xf4; inner[25] = 0x01                          // 500 samples
        return puffinCommandFrame(cmd: inner[2], seq: inner[1], payload: Array(inner.dropFirst(3)), type: inner[0])
    }

    private func whoop5End(trim: Int) -> [UInt8] {
        let inner = [UInt8(49), 0, 2] + le32(1_780_000_000) + [UInt8](repeating: 0, count: 6) + le32(trim) + [1, 2, 3, 4]
        let header: [UInt8] = [0xAA, 1, UInt8(inner.count + 4), 0, 1, 0]
        let crc = crc16Modbus(header)
        return header + [UInt8(truncatingIfNeeded: crc), UInt8(crc >> 8)] + inner + le32(Int(crc32(inner)))
    }

    private func whoop4End(trim: Int) -> [UInt8] {
        frameFromPayload(le32(1_780_000_000) + [0, 0] + le32(0) + le32(trim) + [1, 2, 3, 4], type: 49, seq: 0, cmd: 2)
    }

    private func undated(_ archive: RawHistoryArchive) -> [[UInt8]] {
        ((try? archive.undatedFiles().flatMap { try RawHistoryArchive.records(in: $0) }) ?? []).map(\.frame)
    }

    // MARK: - STRAP-054

    func testRecordsDatedAYearAheadAreOnThePhoneWhenTheStrapIsTold() async throws {
        let nextYear = Int(Date().timeIntervalSince1970) + 365 * 86_400
        let records = [whoop5Record(v18, saying: nextYear), ecgRecord(saying: nextYear + 1),
                       whoop5Record(v26, saying: nextYear + 2)]
        let folder = temporaryFolder(); defer { try? FileManager.default.removeItem(at: folder) }
        let archive = RawHistoryArchive(directory: folder), store = CountingStore()
        var keptWhenTold: [[UInt8]]?
        let backfiller = Backfiller(store: store, deviceId: "test",
                                    ackTrim: { _, _ in keptWhenTold = self.undated(archive) },
                                    rejectedSink: { frames, trim, family in
                                        if case .written(count: 0) = archive.archive(frames, trim: trim, family: family) {
                                            return true
                                        }
                                        return false
                                    })
        backfiller.begin(family: .whoop5)
        for record in records { await backfiller.ingest(record) }
        await backfiller.ingest(whoop5End(trim: 42))
        XCTAssertEqual(keptWhenTold, records)
        XCTAssertEqual(store.hr, 0, "a day that is not known is no day")
        // Next year that date looks right. The records still have no day of their own.
        let replayed = try await archive.replay(into: store, deviceId: "test")
        XCTAssertEqual(replayed, 0)
        XCTAssertEqual(store.hr, 0)
    }

    /// The strap has freed each of these records, so none of them may give way to a newer one.
    func testNoRecordGivesWayHoweverManyFilesThereAre() throws {
        let folder = temporaryFolder(); defer { try? FileManager.default.removeItem(at: folder) }
        var limits = RawHistoryArchive.Limits()
        limits.fileBytes = 1_000
        let archive = RawHistoryArchive(directory: folder, limits: limits)
        let dated = (0..<40).map { whoop5Record(v18, saying: 4_000_000_000 + $0) }, broken = (0..<40).map(unreadable)
        for (one, other) in zip(dated, broken) { try archive.keep([one, other], trim: 1, family: .whoop5, clock: nil) }
        XCTAssertEqual(undated(archive), dated)
        XCTAssertEqual(archive.readAll().map(\.frame), broken)
        XCTAssertGreaterThan(try archive.undatedFiles().count, 2)
        XCTAssertGreaterThan(try archive.unreadableFiles().count, 2)
    }

    /// A record of raw light, or of raw motion with `type` 52, as an MG writes them while raw data is switched on.
    private func highRate(saying unix: Int, type: UInt8 = 47) -> [UInt8] {
        puffinCommandFrame(cmd: 0x80, seq: 20, payload: [0, 0, 0, 0] + le32(unix) + [UInt8](repeating: 9, count: 60), type: type)
    }

    private func keptApart(_ archive: RawHistoryArchive) -> [[UInt8]] {
        ((try? archive.highRateFiles().flatMap { try RawHistoryArchive.records(in: $0) }) ?? []).map(\.frame)
    }

    /// The strap may free them once they are on the phone. They stand apart, so that they take no room from what never gives way.
    func testHighRateRecordsAreKeptApartWhenTheStrapIsTold() async throws {
        let now = Int(Date().timeIntervalSince1970), light = highRate(saying: now - 60), motion = highRate(saying: now - 59, type: 52)
        let folder = temporaryFolder(); defer { try? FileManager.default.removeItem(at: folder) }
        let archives = RawHistoryArchives(root: folder), archive = archives.archive(for: "mg")
        var keptWhenTold: [[UInt8]]?
        let backfiller = Backfiller(store: CountingStore(), deviceId: "mg", ackTrim: { _, _ in keptWhenTold = self.keptApart(archive) },
                                    archives: archives)
        // While acknowledgement is off the strap sends the same block at every sync.
        for _ in 0..<2 {
            backfiller.begin(family: .whoop5)
            for frame in [whoop5Record(v18, saying: now - 60), light, motion] { await backfiller.ingest(frame) }
            let told = await backfiller.take(whoop5End(trim: 1))
            XCTAssertNotNil(told?.endData)
            XCTAssertEqual(told?.found.highRate, 2)
            XCTAssertEqual(told?.found.leftOut.total, 0)
            XCTAssertEqual(keptWhenTold, [light, motion], "and not written twice")
            XCTAssertNil(backfiller.syncAnswer.note, "nothing gave way")
        }
        XCTAssertTrue(archive.readAll().isEmpty)
        XCTAssertTrue(undated(archive).isEmpty)
    }

    /// The file is the only copy, so without it the strap keeps the block, and is told about nothing behind it.
    func testHighRateRecordsThatCannotBeWrittenStayOnTheStrap() async throws {
        let now = Int(Date().timeIntervalSince1970)
        let folder = temporaryFolder(); defer { try? FileManager.default.removeItem(at: folder) }
        let archives = RawHistoryArchives(root: folder), store = CountingStore(), own = archives.directory(for: "mg")
        try FileManager.default.createDirectory(at: own, withIntermediateDirectories: true)
        try Data().write(to: own.appendingPathComponent(RawHistoryArchive.highRateDirectoryName))
        var told: [UInt32] = []
        let backfiller = Backfiller(store: store, deviceId: "mg", ackTrim: { trim, _ in told.append(trim) }, archives: archives)
        backfiller.begin(family: .whoop5)
        for frame in [whoop5Record(v18, saying: now - 60), highRate(saying: now - 60)] { await backfiller.ingest(frame) }
        let held = await backfiller.take(whoop5End(trim: 1))
        XCTAssertEqual(held?.heldBecause, .notArchived)
        XCTAssertEqual(store.hr, 1, "the other records of the block are stored")
        let behind = await backfiller.take(whoop5End(trim: 2))
        XCTAssertEqual(behind?.heldBecause, .earlierBlockHeld)
        XCTAssertTrue(told.isEmpty)
    }

    /// Nothing in Goose is worked out from them, and a day of them is 290 MB. So here the oldest go, and the user hears how many.
    func testTheOldestHighRateRecordsGiveWayAndEachIsCounted() throws {
        let folder = temporaryFolder(); defer { try? FileManager.default.removeItem(at: folder) }
        var limits = RawHistoryArchive.Limits()
        (limits.fileBytes, limits.highRateBytes) = (1_000, 3_000)
        let archive = RawHistoryArchive(directory: folder, limits: limits)
        let records = (0..<40).map { highRate(saying: 1_780_000_000 + $0) }
        try archive.keep([unreadable(1)], trim: 1, family: .whoop5, clock: nil)
        var gone = 0
        for one in records { gone += try archive.keepHighRate([one], trim: 1, clock: nil) }
        let kept = keptApart(archive)
        XCTAssertGreaterThan(gone, 0)
        XCTAssertGreaterThan(kept.count, 5)
        XCTAssertEqual(kept, Array(records.suffix(kept.count)), "the newest stay, in their order")
        XCTAssertEqual(gone + kept.count, records.count)
        XCTAssertEqual(archive.readAll().map(\.frame), [unreadable(1)], "the other stores give nothing away")
        XCTAssertNil(Backfiller.aboutHighRate(gone: 0))
        XCTAssertTrue(Backfiller.aboutHighRate(gone: gone)?.contains("\(gone) older ones were deleted") ?? false)
    }

    /// A long history comes in several syncs, one right after the other. The page shows only what the last one leaves there.
    func testWhatGaveWayIsStillSaidAtTheEndOfTheSyncsThatFollow() async {
        let now = Int(Date().timeIntervalSince1970)
        let folder = temporaryFolder(); defer { try? FileManager.default.removeItem(at: folder) }
        var limits = RawHistoryArchive.Limits()
        (limits.fileBytes, limits.highRateBytes) = (1_000, 3_000)
        let backfiller = Backfiller(store: CountingStore(), deviceId: "mg", ackTrim: { _, _ in }, archives: RawHistoryArchives(root: folder, limits: limits))
        var gone = 0
        backfiller.begin(family: .whoop5)
        for block in 0..<40 {
            await backfiller.ingest(highRate(saying: now - 100 + block))
            gone += await backfiller.take(whoop5End(trim: block + 1))?.found.highRateGone ?? 0
        }
        XCTAssertGreaterThan(gone, 1)
        backfiller.begin(family: .whoop5, continuedAfterRows: true)
        backfiller.begin(family: .whoop5, continuedAfterRows: true)
        XCTAssertEqual(backfiller.syncAnswer.note, Backfiller.aboutHighRate(gone: gone))
        backfiller.begin(family: .whoop5)
        XCTAssertNil(backfiller.syncAnswer.note, "a sync of its own begins anew")
    }

    /// Nobody may be told about a frame that nobody kept.
    func testWithoutAnArchiveABlockWithAFrameThatBecameNoRowIsHeld() async {
        var told: [UInt32] = []
        let backfiller = Backfiller(store: CountingStore(), deviceId: "test", ackTrim: { trim, _ in told.append(trim) })
        backfiller.begin(family: .whoop4)
        await backfiller.ingest(unreadable(1))
        let held = await backfiller.take(whoop4End(trim: 1))
        XCTAssertEqual(held?.heldBecause, .noArchive)
        XCTAssertTrue(told.isEmpty)
    }

    // MARK: - An END only when every frame is stored

    /// Bytes that became no frame say so, and an END may not be told over them, nor any END behind it.
    func testAfterAFrameWasLostOnTheWayNothingOfThatSyncIsTold() async {
        var told: [UInt32] = []
        let store = CountingStore()
        let backfiller = Backfiller(store: store, deviceId: "test", ackTrim: { trim, _ in told.append(trim) })
        backfiller.begin(family: .whoop4)
        await backfiller.ingest(bytes(v25))
        await backfiller.ingest(whoop4End(trim: 1))
        await backfiller.ingest(bytes(v25))
        backfiller.frameMissed()
        let first = await backfiller.take(whoop4End(trim: 2))
        await backfiller.ingest(bytes(v25))
        let behind = await backfiller.take(whoop4End(trim: 3))
        let empty = await backfiller.take(whoop4End(trim: 4))
        XCTAssertEqual([first, behind, empty].map { $0?.heldBecause }, [.frameMissed, .earlierBlockHeld, .earlierBlockHeld])
        XCTAssertEqual(store.gravity, 3, "what came is stored all the same")
        XCTAssertFalse(backfiller.persistStalled, "the store is not at fault")
        XCTAssertTrue(backfiller.holdsBack)
        XCTAssertEqual(told, [1])

        backfiller.begin(family: .whoop4)
        for frame in [bytes(v25), whoop4End(trim: 2), bytes(v25), whoop4End(trim: 3)] { await backfiller.ingest(frame) }
        XCTAssertEqual(told, [1, 2, 3], "the next sync brings it again")
        XCTAssertFalse(backfiller.holdsBack)
    }

    /// Each sync has a `Backfiller` of its own here, as after a stop of the app: unresolved damage stays held across
    /// retries and latches holdback for later blocks until a verified intact replay arrives.
    func testABlockWithADamagedFrameStaysHeldUntilAnIntactReplayArrives() async throws {
        let folder = temporaryFolder(); defer { try? FileManager.default.removeItem(at: folder) }
        let archives = RawHistoryArchives(root: folder), store = try await WhoopStore.inMemory()
        let now = Int(Date().timeIntervalSince1970)
        func damaged(_ second: Int, at place: Int = 40) -> [UInt8] {
            var frame = whoop5Record(v18, saying: now - second)
            frame[place] ^= 0xff
            return frame
        }
        /// Nil for a block that is told.
        func sync(_ blocks: [(frames: [[UInt8]], trim: Int)]) async -> [HistoryHeldReason?] {
            let backfiller = Backfiller(store: store, deviceId: "mg", ackTrim: { _, _ in }, archives: archives)
            backfiller.begin(family: .whoop5)
            var held: [HistoryHeldReason?] = []
            for block in blocks {
                for frame in block.frames { await backfiller.ingest(frame) }
                held.append(await backfiller.take(whoop5End(trim: block.trim))?.heldBecause)
            }
            return held
        }
        let whole = whoop5Record(v18, saying: now - 60)
        // The link damaged it, and the second copy is whole.
        let first = await sync([([whole, damaged(59)], 1)])
        XCTAssertEqual(first, [.frameBroken])
        XCTAssertEqual(archives.archive(for: "mg").readAll().map(\.frame), [damaged(59)], "kept as it came")
        let second = await sync([([whole, whoop5Record(v18, saying: now - 59)], 1)])
        XCTAssertEqual(second, [nil])

        // Repeated damaged frames NEVER pass on retry; later blocks stay held until intact replays arrive.
        let two = [(frames: [damaged(50)], trim: 2), (frames: [damaged(40)], trim: 3)]
        let both = await sync(two)
        let repeated = await sync(two)
        let repaired = await sync([(frames: [whoop5Record(v18, saying: now - 50)], trim: 2),
                                   (frames: [whoop5Record(v18, saying: now - 40)], trim: 3)])
        XCTAssertEqual(both, [.frameBroken, .earlierBlockHeld])
        XCTAssertEqual(repeated, [.frameBroken, .earlierBlockHeld])
        XCTAssertEqual(repaired, [nil, nil])

        // Cutting the block elsewhere or damaging a different byte still holds until an intact replay arrives.
        let cut = await sync([([damaged(30)], 4)]), elsewhere = await sync([([whole, damaged(30)], 5)])
        let cutClean = await sync([([whole, whoop5Record(v18, saying: now - 30)], 5)])
        XCTAssertEqual(cut + elsewhere + cutClean, [.frameBroken, .frameBroken, nil])
        let here = await sync([([damaged(20, at: 41)], 6)]), there = await sync([([damaged(20, at: 42)], 6)])
        let clean = await sync([([whoop5Record(v18, saying: now - 20)], 6)])
        XCTAssertEqual(here + there + clean, [.frameBroken, .frameBroken, nil])
    }

    /// The strap says that it is done, and the last records got no END. They come again, so this was not the whole history.
    func testASyncThatEndsWithRecordsInAnOpenBlockHoldsSomethingBack() async {
        let backfiller = Backfiller(store: CountingStore(), deviceId: "test", ackTrim: { _, _ in }, rejectedSink: { _, _, _ in true })
        let complete = frameFromPayload([], type: 49, seq: 0, cmd: 3), text = frameFromPayload([1, 2, 3, 4, 5], type: 50)
        let event = frameFromPayload([0] + le32(Int(Date().timeIntervalSince1970)), type: 48, seq: 1, cmd: 10)
        var damaged = event
        damaged[damaged.count - 1] ^= 0xff
        let cases = [([], false), ([text, event], false), ([damaged], true), ([event, bytes(v25)], true)] as [([[UInt8]], Bool)]
        for (place, (rest, holdsBack)) in cases.enumerated() {
            backfiller.begin(family: .whoop4)
            for frame in [bytes(v25), whoop4End(trim: 1)] + rest + [complete] { await backfiller.ingest(frame) }
            XCTAssertFalse(backfiller.isBackfilling)
            XCTAssertEqual(backfiller.holdsBack, holdsBack, "\(place)")
            // The same when the strap falls silent.
            backfiller.begin(family: .whoop4)
            for frame in [bytes(v25), whoop4End(trim: 1)] + rest { await backfiller.ingest(frame) }
            backfiller.timeoutFired()
            XCTAssertEqual(backfiller.holdsBack, holdsBack, "\(place), without a word")
        }
    }

    /// What a phone gives to the block while a sync runs. The rest is live.
    func testOnlyWhatIsKnownToBeLiveStaysOutOfTheBlock() {
        for type in UInt8(30)...60 {
            let isLive = [35, 36, 37, 38, 40, 41, 43, 51].contains(type)
            let four = frameFromPayload([1, 2, 3, 4], type: type), five = puffinCommandFrame(cmd: 1, seq: 1, payload: [0], type: type)
            XCTAssertEqual(belongsToSync(four, family: .whoop4), !isLive, "\(type)")
            XCTAssertEqual(belongsToSync(five, family: .whoop5), !isLive, "\(type)")
            var broken = five
            broken[broken.count - 1] ^= 0xff
            XCTAssertTrue(belongsToSync(broken, family: .whoop5), "its type can be what is damaged")
        }
    }

    // MARK: - A block without its END

    /// The strap may be told about a block only when every frame before it in the sync is kept as well.
    func testNothingIsToldAfterFramesOfTheSyncWereLetGo() async {
        let start = frameFromPayload([], type: 49, seq: 0, cmd: 1), complete = frameFromPayload([], type: 49, seq: 0, cmd: 3)
        var told: [UInt32] = []
        let store = CountingStore()
        let backfiller = Backfiller(store: store, deviceId: "test", ackTrim: { trim, _ in told.append(trim) })

        backfiller.begin(family: .whoop4)
        await backfiller.ingest(bytes(v25))
        await backfiller.ingest(complete)
        XCTAssertEqual(store.gravity, 1, "a block that the strap left open is stored")
        for frame in [start, bytes(v25), whoop4End(trim: 43)] { await backfiller.ingest(frame) }
        XCTAssertTrue(told.isEmpty)

        backfiller.begin(family: .whoop4)
        await backfiller.ingest(bytes(v25))
        backfiller.timeoutFired()
        for frame in [start, bytes(v25), whoop4End(trim: 44)] { await backfiller.ingest(frame) }
        XCTAssertTrue(told.isEmpty)

        backfiller.begin(family: .whoop4)
        await backfiller.ingest(complete)
        for frame in [bytes(v25), start, bytes(v25), whoop4End(trim: 45)] { await backfiller.ingest(frame) }
        XCTAssertTrue(told.isEmpty, "a record that came when no block was open")

        // A new sync brings all of it again.
        backfiller.begin(family: .whoop4)
        for frame in [start, bytes(v25), whoop4End(trim: 46), complete] { await backfiller.ingest(frame) }
        XCTAssertEqual(told, [46])
    }

    func testAnEndForABlockThatTheTimeoutThrewAwayIsNotAcked() async {
        var acked: [UInt32] = []
        let backfiller = Backfiller(store: CountingStore(), deviceId: "test", ackTrim: { trim, _ in acked.append(trim) })
        backfiller.begin(family: .whoop4)
        await backfiller.ingest(bytes(v25))
        backfiller.timeoutFired()
        await backfiller.ingest(whoop4End(trim: 42))
        XCTAssertTrue(acked.isEmpty)
    }

    func testARecordThatCameBeforeTheStartIsStoredWithItsBlock() async {
        let store = CountingStore()
        let backfiller = Backfiller(store: store, deviceId: "test", ackTrim: { _, _ in })
        backfiller.begin(family: .whoop4)
        await backfiller.ingest(bytes(v25))
        await backfiller.ingest(frameFromPayload([], type: 49, seq: 0, cmd: 1))
        await backfiller.ingest(whoop4End(trim: 42))
        XCTAssertEqual(store.gravity, 1)
    }

    // MARK: - STRAP-055

    /// Records this version cannot read: each differs from the next in one byte.
    private func unreadable(_ marker: Int) -> [UInt8] {
        [0xAA, 0x01, 0x00, 0x00, 47, 18] + [UInt8](repeating: UInt8(marker), count: 24)
    }

    func testAWriteCutOffHalfWaySpoilsOnlyTheRecordItWasWriting() throws {
        let folder = temporaryFolder(); defer { try? FileManager.default.removeItem(at: folder) }
        let archive = RawHistoryArchive(directory: folder)
        _ = archive.archive([unreadable(1), unreadable(2)], trim: 1, family: .whoop4)
        let whole = try Data(contentsOf: archive.fileURL)
        try whole.dropLast(20).write(to: archive.fileURL)
        _ = archive.archive([unreadable(3)], trim: 2, family: .whoop4)
        _ = archive.archive([unreadable(4)], trim: 3, family: .whoop4)
        XCTAssertEqual(archive.readAll().map(\.frame), [unreadable(1), unreadable(3), unreadable(4)])
    }

    /// What earlier builds left behind: a half line, and a whole record written straight behind it.
    func testARecordThatWasWrittenBehindAHalfLineCanBeRead() throws {
        let folder = temporaryFolder(); defer { try? FileManager.default.removeItem(at: folder) }
        let archive = RawHistoryArchive(directory: folder)
        _ = archive.archive([unreadable(1)], trim: 1, family: .whoop4)
        let line = try Data(contentsOf: archive.fileURL)
        try (line.dropLast(20) + line).write(to: archive.fileURL)
        XCTAssertEqual(archive.readAll().map(\.frame), [unreadable(1)])
    }

    /// A file that could not be read as text was once taken for an empty one.
    func testDamagedBytesDoNotCostTheOtherRecords() throws {
        let folder = temporaryFolder(); defer { try? FileManager.default.removeItem(at: folder) }
        let archive = RawHistoryArchive(directory: folder)
        _ = archive.archive([unreadable(1)], trim: 1, family: .whoop4)
        try (Data([0xFF, 0xFE, 0x0A]) + Data(contentsOf: archive.fileURL)).write(to: archive.fileURL)
        _ = archive.archive([unreadable(2)], trim: 2, family: .whoop4)
        XCTAssertEqual(archive.readAll().map(\.frame), [unreadable(1), unreadable(2)])
    }

    func testABlockTheStrapSendsAgainIsNotWrittenTwice() {
        let folder = temporaryFolder(); defer { try? FileManager.default.removeItem(at: folder) }
        let archive = RawHistoryArchive(directory: folder)
        let block = [unreadable(1), unreadable(2), whoop5Record(v18, saying: 4_000_000_000)]
        for _ in 0..<3 {
            _ = archive.archive(Array(block.prefix(2)), trim: 1, family: .whoop4)
            _ = archive.archive([block[2]], trim: 1, family: .whoop5)
        }
        XCTAssertEqual(archive.readAll().map(\.frame), Array(block.prefix(2)))
        XCTAssertEqual(undated(archive), [block[2]])
    }

    // MARK: - strap-95

    /// An offload EVENT also goes through the live collector while a sync runs so a dropped link does not lose a fresh wrist
    /// event, but one recorded while the strap's clock was lost (`31_000_000`, `behindSec: 0`) must never become a live row
    /// stamped at `receivedAt` (`now`); the block sets it aside in `undated_history/` instead.
    func testAnOffloadEventFromALostClockWritesNoLiveRowAtNow() async throws {
        let now = Int(Date().timeIntervalSince1970), lost = 31_000_000
        func whoop4Event(saying unix: Int) -> [UInt8] {
            frameFromPayload([0] + le32(unix), type: 48, seq: 1, cmd: 10)
        }
        func whoop5Event(saying unix: Int) -> [UInt8] {
            puffinCommandFrame(cmd: 10, seq: 1, payload: [0] + le32(unix), type: 48)
        }
        let folder = temporaryFolder(); defer { try? FileManager.default.removeItem(at: folder) }
        let archives = RawHistoryArchives(root: folder)
        let cases: [(id: String, family: DeviceFamily, lostEvent: [UInt8], recentEvent: [UInt8], end: [UInt8])] = [
            ("whoop-4", .whoop4, whoop4Event(saying: lost), whoop4Event(saying: now - 600), whoop4End(trim: 1)),
            ("whoop-5", .whoop5, whoop5Event(saying: lost), whoop5Event(saying: now - 600), whoop5End(trim: 1)),
        ]

        for entry in cases {
            let store = try await WhoopStore.inMemory()
            let agreedClock = ClockRef(device: now, wall: now)
            let collector = Collector(
                store: store,
                deviceId: entry.id,
                policy: CollectorPolicy(maxFrames: .max, maxInterval: .infinity),
                now: { now }
            )
            collector.family = entry.family
            collector.clockRef = agreedClock

            var acked: [UInt32] = []
            let backfiller = Backfiller(
                store: store,
                deviceId: entry.id,
                ackTrim: { trim, _ in acked.append(trim) },
                archives: archives
            )
            backfiller.clockRef = agreedClock
            backfiller.begin(family: entry.family)

            switch entry.family {
            case .whoop4:
                let liveHR = frameFromPayload(
                    Array(le32(now).dropFirst()) + [0, 0, 68, 0],
                    type: 40,
                    seq: 1,
                    cmd: UInt8(now & 0xff)
                )
                collector.ingest(liveHR, receivedAt: now)
            case .whoop5:
                collector.ingestStandardHR(
                    hr: 68,
                    rr: [],
                    contact: .supportedDetected,
                    family: .whoop5,
                    atRecvMs: Int64(now) * 1_000
                )
            }

            let parsedLost = parseFrame(entry.lostEvent, family: entry.family)
            XCTAssertTrue(parsedLost.ok, entry.id)
            XCTAssertEqual(parsedLost.typeName, "EVENT", entry.id)
            collector.ingest(frame: entry.lostEvent, parsed: parsedLost, receivedAt: now)
            await backfiller.ingest(entry.lostEvent)
            await backfiller.ingest(entry.end)
            await collector.flush()
            await collector.flushStandardHR()

            let hrRows = try await store.hrSamples(deviceId: entry.id, from: now - 10, to: now + 10, limit: 10)
            XCTAssertEqual(hrRows.map(\.ts), [now], entry.id)

            let allEvents = try await store.events(deviceId: entry.id, from: 0, to: now + 86_400, limit: 10)
            let wristEvents = allEvents.filter { $0.kind != StandardHRMapping.contactEventKind }
            XCTAssertTrue(wristEvents.isEmpty, "\(entry.id): lost-clock offload EVENT must write zero live rows at now")
            XCTAssertEqual(collector.sessionLeftOut.count(.impossibleDate), 1, entry.id)
            XCTAssertEqual(undated(archives.archive(for: entry.id)), [entry.lostEvent], entry.id)
            XCTAssertEqual(acked, [1], entry.id)

            let parsedRecent = parseFrame(entry.recentEvent, family: entry.family)
            collector.ingest(frame: entry.recentEvent, parsed: parsedRecent, receivedAt: now)
            await collector.flush()
            let afterValid = try await store.events(deviceId: entry.id, from: 0, to: now + 86_400, limit: 10)
                .filter { $0.kind != StandardHRMapping.contactEventKind }
            XCTAssertEqual(afterValid.map(\.ts), [now - 600], entry.id)
            XCTAssertEqual(afterValid.map(\.kind), ["WRIST_OFF(10)"], entry.id)
        }
    }
}
