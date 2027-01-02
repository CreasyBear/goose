import Foundation
import GRDB
import XCTest
@testable import StrandCore
import WhoopProtocol
import WhoopStore

/// A frame that is lost whole leaves no sign but the number in the END of its block, and a strap never goes past a block that is
/// held. These run whole syncs of a made-up strap into a store, each with a `Backfiller` of its own, as after a stop of the app.
@MainActor
final class StrapFrameCountTests: XCTestCase {
    /// A strap as donor fact F20 describes it. A request brings every block it was not told about, oldest first. It waits
    /// for the answer to each END, repeats an END that nobody answers four times, and then says nothing more.
    @MainActor
    private final class MadeUpStrap {
        struct Block { let records: [[UInt8]], trim: Int, says: Int }
        private(set) var blocks: [Block]
        var store: WhoopStore

        init(_ blocks: [Block], store: WhoopStore) { self.blocks = blocks; self.store = store }

        /// One sync. `lost` and `stray` get a block's cursor and the place of a record: whether that record does not arrive,
        /// and whether bytes come in front of it that become no frame. Place -1 is in front of the START. Returns why each
        /// block was held, and nil for one that the strap may free. With `isTold` false the answer stays in the app, as while
        /// acknowledgement is off.
        func sync(isTold: Bool = true, lost: (Int, Int) -> Bool = { _, _ in false },
                  stray: (Int, Int) -> Bool = { _, _ in false }) async -> [HistoryHeldReason?] {
            var told: UInt32?
            let backfiller = Backfiller(store: store, deviceId: "mg", ackTrim: { trim, _ in if isTold { told = trim } })
            backfiller.begin(family: .whoop5)
            var held: [HistoryHeldReason?] = []
            for block in blocks {
                told = nil
                if stray(block.trim, -1) { await backfiller.ingest([]) }
                await backfiller.ingest(StrapFrameCountTests.framed([49, 0, 1, 0]))
                for (place, record) in block.records.enumerated() {
                    if stray(block.trim, place) { await backfiller.ingest([]) }
                    if !lost(block.trim, place) { await backfiller.ingest(record) }
                }
                let end = StrapFrameCountTests.end(block)
                held.append(await backfiller.take(end)?.heldBecause)
                for _ in 0..<4 where told == nil { await backfiller.ingest(end) }
                guard told == UInt32(block.trim) else { break }
                blocks.removeFirst()
            }
            backfiller.timeoutFired()
            backfiller.linkEnded()
            return held
        }
    }

    // MARK: - Frames

    private static let v18 = "aa01740001003fb12f1280733d8401b69f266a66460066025a0265020000000000007b0a8d656463ff0012163cf6a439bf2924fd3ed763fe3e3200aa000000000000000000f7000901f10b0007010c020c00000000000000000000000000000000000000000000000100656f1e1e0000009d61a7c00000003e862817"
    private let start = Int(Date().timeIntervalSince1970) - 3_600

    private static func le32(_ value: Int) -> [UInt8] { (0..<4).map { UInt8((value >> (8 * $0)) & 0xff) } }

    private static func framed(_ inner: [UInt8]) -> [UInt8] {
        let header: [UInt8] = [0xAA, 1, UInt8(inner.count + 4), 0, 1, 0]
        let crc = crc16Modbus(header)
        return header + [UInt8(truncatingIfNeeded: crc), UInt8(crc >> 8)] + inner + le32(Int(crc32(inner)))
    }

    private static func end(_ block: MadeUpStrap.Block) -> [UInt8] {
        framed([49, 0, 2] + le32(1_780_000_000) + [0, 0] + le32(block.says) + le32(block.trim) + [1, 2, 3, 4])
    }

    /// A record of an MG with a heart rate, `second` seconds after the first.
    private func record(_ second: Int) throws -> [UInt8] {
        var frame = try XCTUnwrap(RawHistoryArchive.frame(hex: Self.v18))
        frame.replaceSubrange(15..<19, with: Self.le32(start + second))
        frame.replaceSubrange((frame.count - 4)..., with: Self.le32(Int(crc32(Array(frame[8..<(frame.count - 4)])))))
        return frame
    }

    /// Blocks of five records, with the cursors 11, 12 and so on, and the number that each END says.
    private func makeStrap(says: [Int], store: WhoopStore) throws -> MadeUpStrap {
        let blocks = try says.enumerated().map { place, number in
            MadeUpStrap.Block(records: try (0..<5).map { try record(5 * place + $0) }, trim: 11 + place, says: number)
        }
        return MadeUpStrap(blocks, store: store)
    }

    /// One sync that brings one block, and why it is held. Every sync has a `Backfiller` of its own.
    private func bring(_ frames: [[UInt8]], trim: Int, says: Int, to store: WhoopStore) async -> HistoryHeldReason? {
        let backfiller = Backfiller(store: store, deviceId: "mg", ackTrim: { _, _ in },
                                    rejectedSink: { _, _, _ in true })
        backfiller.begin(family: .whoop5)
        await backfiller.ingest(Self.framed([49, 0, 1, 0]))
        for frame in frames { await backfiller.ingest(frame) }
        return await backfiller.take(Self.end(.init(records: [], trim: trim, says: says)))?.heldBecause
    }

    private func damaged(_ frame: [UInt8]) -> [UInt8] {
        var frame = frame
        frame[40] ^= 0xff
        return frame
    }

    /// The seconds that have a heart rate.
    private func seconds(_ store: WhoopStore) async throws -> [Int] {
        try await store.hrSamples(deviceId: "mg", from: 0, to: Int.max, limit: 1_000).map { $0.ts - start }
    }

    // MARK: - Tests

    func testTheNumberStandsInTheEndOfBothStraps() throws {
        let real = try XCTUnwrap(RawHistoryArchive.frame(hex: "aa011c00010023d1316a0284a3266a0a373d00000041b601001000000000000044d21e3d"))
        XCTAssertEqual(StrapFrameCount.said(in: real, family: .whoop5), 61)
        let four = frameFromPayload(Self.le32(1_780_000_000) + [0, 0] + Self.le32(50) + Self.le32(7) + [1, 2, 3, 4], type: 49, seq: 0, cmd: 2)
        XCTAssertEqual(StrapFrameCount.said(in: four, family: .whoop4), 50)
        XCTAssertNil(StrapFrameCount.said(in: Self.end(.init(records: [], trim: 1, says: 0)), family: .whoop5), "0 is no number")
        XCTAssertNil(StrapFrameCount.said(in: Self.framed([49, 0, 2, 0, 0, 0, 0, 0, 0, 1, 0]), family: .whoop5), "the checksum is no number")
    }

    func testAFrameThatIsLostWholeIsAskedForAgainOnceTheNumberHasFitted() async throws {
        let store = try await WhoopStore.inMemory(), strap = try makeStrap(says: [5, 5, 5], store: store)
        let first = await strap.sync(lost: { $0 == 12 && $1 == 2 })
        XCTAssertEqual(first, [nil, .frameMissed])
        XCTAssertEqual(strap.blocks.map(\.trim), [12, 13], "the strap still has the record")
        let some = try await seconds(store)
        XCTAssertEqual(some, [0, 1, 2, 3, 4, 5, 6, 8, 9], "what came is stored")
        let second = await strap.sync()
        XCTAssertEqual(second, [nil, nil])
        let all = try await seconds(store)
        XCTAssertEqual(all, Array(0..<15))
    }

    /// Every meaningful declared count (`says > 0`) is enforced from the very first block (both short and excess).
    /// Only `says == 0` (no declared count) imposes no count check.
    func testDeclaredCountIsCheckedFromTheFirstBlockForShortAndExcessFrames() async throws {
        let zeroStore = try await WhoopStore.inMemory(), zeroStrap = try makeStrap(says: [0, 0, 0], store: zeroStore)
        let zeroHeld = await zeroStrap.sync()
        XCTAssertEqual(zeroHeld, [nil, nil, nil], "0 means no declared count")
        XCTAssertTrue(zeroStrap.blocks.isEmpty)

        // Short count on the very first block (5 arrived, 7 declared): held immediately and across retries.
        let shortStore = try await WhoopStore.inMemory(), shortStrap = try makeStrap(says: [7, 7, 7], store: shortStore)
        let shortFirst = await shortStrap.sync()
        let shortSecond = await shortStrap.sync()
        XCTAssertEqual(shortFirst, [.frameMissed])
        XCTAssertEqual(shortSecond, [.frameMissed])
        XCTAssertEqual(shortStrap.blocks.map(\.trim), [11, 12, 13], "no ACK emitted for short first block")

        // Excess frames on the very first block (5 arrived, 3 declared): held immediately and across retries.
        let excessStore = try await WhoopStore.inMemory(), excessStrap = try makeStrap(says: [3, 3, 3], store: excessStore)
        let excessFirst = await excessStrap.sync()
        let excessSecond = await excessStrap.sync()
        XCTAssertEqual(excessFirst, [.frameMissed])
        XCTAssertEqual(excessSecond, [.frameMissed])
        XCTAssertEqual(excessStrap.blocks.map(\.trim), [11, 12, 13], "no ACK emitted for excess first block")
    }

    /// A declared count mismatch is NEVER given up on retry; ACK resumes only on a verified complete replay.
    func testCountMismatchIsNeverGivenUpOnRetryAndOnlyPassesAfterCompleteReplay() async throws {
        let store = try await WhoopStore.inMemory(), strap = try makeStrap(says: [5, 7, 8, 9], store: store)
        let first = await strap.sync()
        XCTAssertEqual(first, [nil, .frameMissed])
        let second = await strap.sync()
        XCTAssertEqual(second, [.frameMissed], "repeated mismatch must remain held with zero ACK")
        XCTAssertEqual(strap.blocks.map(\.trim), [12, 13, 14])

        // Verified complete replay of block 12 with all 7 intact frames matching says: 7 passes cleanly.
        let complete = try (5..<12).map { try record($0) }
        let replay = await bring(complete, trim: 12, says: 7, to: store)
        XCTAssertNil(replay)
    }

    /// Partial fragments across separate syncs never pass while the replay itself is incomplete;
    /// ACK is granted only once a single verified complete replay arrives.
    func testIncompleteReplaysNeverAckUntilAVerifiedCompleteReplayArrives() async throws {
        let store = try await WhoopStore.inMemory(), strap = try makeStrap(says: [5, 5, 5], store: store)
        let first = await strap.sync(lost: { $0 == 12 && $1 == 1 })
        let second = await strap.sync(lost: { $0 == 12 && $1 == 2 })
        XCTAssertEqual([first, second], [[nil, .frameMissed], [.frameMissed]])
        XCTAssertEqual(strap.blocks.map(\.trim), [12, 13])
        let third = await strap.sync()
        XCTAssertEqual(third, [nil, nil])
        XCTAssertTrue(strap.blocks.isEmpty)
        let all = try await seconds(store)
        XCTAssertEqual(all, Array(0..<15))
    }

    /// Repeated incomplete copies NEVER fall through to ACK; retries stop cleanly until a verified complete replay arrives.
    func testRepeatedIncompleteCopiesHoldAndStopSyncingWithoutAck() async throws {
        let store = try await WhoopStore.inMemory(), strap = try makeStrap(says: [5, 5], store: store)
        var held: [[HistoryHeldReason?]] = []
        for came in [[0, 1, 2], [0, 1, 3], [2, 3], [0], [1]] {
            held.append(await strap.sync(lost: { $0 == 12 && !came.contains($1) }))
        }
        XCTAssertEqual(held, [[nil, .frameMissed], [.frameMissed], [.frameMissed], [.frameMissed], [.frameMissed]])
        XCTAssertEqual(strap.blocks.map(\.trim), [12], "incomplete block 12 must remain unacknowledged on the strap")
        let complete = await strap.sync()
        XCTAssertEqual(complete, [nil])
        XCTAssertTrue(strap.blocks.isEmpty)
        let all = try await seconds(store)
        XCTAssertEqual(all, Array(0..<10))

        // Repeated identical incomplete copy stops backfilling retries cleanly without emitting ACK.
        let stopStore = try await WhoopStore.inMemory()
        var told: [UInt32] = []
        let records = try (0..<4).map { try record($0) }
        let endFrame = Self.end(.init(records: [], trim: 20, says: 5))
        for attempt in 1...2 {
            let backfiller = Backfiller(store: stopStore, deviceId: "mg", ackTrim: { trim, _ in told.append(trim) })
            backfiller.begin(family: .whoop5)
            await backfiller.ingest(Self.framed([49, 0, 1, 0]))
            for frame in records { await backfiller.ingest(frame) }
            let answer = await backfiller.take(endFrame)
            XCTAssertEqual(answer?.heldBecause, .frameMissed, "attempt \(attempt)")
            XCTAssertEqual(answer?.found.neverCame, 0, "held verdict never advances")
            if attempt == 2 {
                XCTAssertFalse(backfiller.isBackfilling, "repeated identical loss must stop the sync cleanly")
            }
        }
        XCTAssertTrue(told.isEmpty)
    }

    /// Empty copies never unlock a held block; only a verified complete replay advances the strap.
    func testEmptyCopiesNeverAckAndOnlyCompleteReplayClearsBlock() async throws {
        let store = try await WhoopStore.inMemory(), strap = try makeStrap(says: [5, 5], store: store)
        var held = [await strap.sync(lost: { $0 == 12 && $1 == 4 })]
        for _ in 0..<3 { held.append(await strap.sync(lost: { _, _ in true })) }
        XCTAssertEqual(held, [[nil, .frameMissed], [.frameMissed], [.frameMissed], [.frameMissed]])
        XCTAssertEqual(strap.blocks.map(\.trim), [12])
        held.append(await strap.sync())
        XCTAssertEqual(held.last, [nil])
        XCTAssertTrue(strap.blocks.isEmpty)
        let all = try await seconds(store)
        XCTAssertEqual(all, Array(0..<10))
    }

    /// Changing the END cut does not bypass completeness: repeated short copies stay held until a complete 5-record replay.
    func testABlockWhoseEndChangesStillRequiresCompleteReplay() async throws {
        func syncs(_ copies: [([Int], Int)]) async throws -> [HistoryHeldReason?] {
            let store = try await WhoopStore.inMemory()
            var held: [HistoryHeldReason?] = []
            for (seconds, trim) in [([0, 1, 2, 3, 4], 1)] + copies {
                held.append(await bring(try seconds.map { try record($0) }, trim: trim, says: 5, to: store))
            }
            return held
        }
        let same = try await syncs([([5, 6, 7, 8], 2), ([5, 6, 7, 8], 3), ([5, 6, 7, 8, 9], 3)])
        XCTAssertEqual(same, [nil, .frameMissed, .frameMissed, nil])
        let parts = try await syncs([([5, 6, 7], 2), ([5, 6, 8], 3), ([5, 7, 9], 2), ([5, 6, 7, 8, 9], 3)])
        XCTAssertEqual(parts, [nil, .frameMissed, .frameMissed, .frameMissed, nil])
    }

    /// Damaged copies and short replays stay held until all declared records arrive intact in one replay.
    func testADamagedCopyOfARecordStaysHeldUntilCompleteIntactReplay() async throws {
        let store = try await WhoopStore.inMemory()
        let block = try (10..<13).map { try record($0) }
        var held = [await bring(try (0..<3).map { try record($0) }, trim: 1, says: 3, to: store)]
        held.append(await bring([block[0], damaged(block[0])], trim: 2, says: 3, to: store))
        held.append(await bring([block[1], damaged(block[1])], trim: 2, says: 3, to: store))
        held.append(await bring([block[2]], trim: 2, says: 3, to: store))
        held.append(await bring(block, trim: 2, says: 3, to: store))
        XCTAssertEqual(held, [nil, .frameMissed, .frameMissed, .frameMissed, nil])
        let all = try await seconds(store)
        XCTAssertEqual(all, [0, 1, 2, 10, 11, 12])
    }

    /// A strap without a place in its memory ends every block with the same eight bytes. After a START, or at another moment, it
    /// is not the same END again: a block came of which nothing arrived.
    func testABlockOfWhichNothingArrivedIsNotTheLastEndAgain() async throws {
        func end(at unix: Int) -> [UInt8] {
            Self.framed([49, 0, 2] + Self.le32(unix) + [0, 0] + Self.le32(5) + Self.le32(0xFFFF_FFFF) + [1, 2, 3, 4])
        }
        func sync(_ rest: [[UInt8]]) async throws -> [HistoryHeldReason?] {
            let backfiller = Backfiller(store: try await WhoopStore.inMemory(), deviceId: "mg", ackTrim: { _, _ in })
            backfiller.begin(family: .whoop5)
            for second in 0..<5 { await backfiller.ingest(try record(second)) }
            var held: [HistoryHeldReason?] = []
            for frame in [end(at: 1_780_000_000)] + rest {
                if let answer = await backfiller.take(frame) { held.append(answer.heldBecause) }
            }
            return held
        }
        let again = try await sync([end(at: 1_780_000_000)])
        XCTAssertEqual(again, [nil, nil])
        let started = try await sync([Self.framed([49, 0, 1, 0]), end(at: 1_780_000_000)])
        XCTAssertEqual(started, [nil, .frameMissed])
        let later = try await sync([end(at: 1_780_000_060)])
        XCTAssertEqual(later, [nil, .frameMissed])
    }

    /// Declared count enforcement never decays or rests after repeated loss.
    func testDeclaredCountStaysEnforcedAfterRepeatedLoss() async throws {
        let store = try await WhoopStore.inMemory(), strap = try makeStrap(says: [5, 6, 5, 5], store: store)
        let first = await strap.sync()
        XCTAssertEqual(first, [nil, .frameMissed])
        let second = await strap.sync()
        XCTAssertEqual(second, [.frameMissed])
        XCTAssertEqual(strap.blocks.map(\.trim), [12, 13, 14])
    }

    /// Two blocks of a strap without a flash cursor have the same END. What was asked for the first says nothing of the second.
    func testABlockThatWasHandedOverIsForgotten() async throws {
        let store = try await WhoopStore.inMemory()
        func sync(_ seconds: Range<Int>) async throws -> HistoryHeldReason? {
            let backfiller = Backfiller(store: store, deviceId: "mg", ackTrim: { _, _ in })
            backfiller.begin(family: .whoop5)
            for second in seconds { await backfiller.ingest(try record(second)) }
            return await backfiller.take(Self.end(.init(records: [], trim: 0xFFFF_FFFF, says: 5)))?.heldBecause
        }
        var held: [HistoryHeldReason?] = []
        for seconds in [0..<5, 5..<7, 5..<8, 5..<9, 5..<10, 10..<14] { held.append(try await sync(seconds)) }
        XCTAssertEqual(held, [nil, .frameMissed, .frameMissed, .frameMissed, nil, .frameMissed])
    }

    /// Without its notes nobody can say whether a block is whole, so it is held like one that the store could not take.
    func testANoteThatCannotBeWrittenOrReadHoldsTheBlock() async throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent("strap-frames-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        let dbPath = dir.appendingPathComponent("store.sqlite").path
        var store = try await WhoopStore(path: dbPath)
        defer {
            try? store.close()
            try? FileManager.default.removeItem(at: dir)
        }
        let strap = try makeStrap(says: [5, 5, 7], store: store)
        func setDeny(_ enabled: Bool) async throws {
            try store.close()
            do {
                let fixture: any DatabaseWriter = try DatabaseQueue(path: dbPath)
                defer { try? fixture.close() }
                try await fixture.write { db in
                    if enabled {
                        try db.execute(sql: """
                            CREATE TRIGGER deny_note BEFORE INSERT ON cursors WHEN NEW.name LIKE 'strap_asked_%'
                            BEGIN SELECT RAISE(ABORT, 'synthetic failure'); END
                            """)
                    } else {
                        try db.execute(sql: "DROP TRIGGER deny_note")
                    }
                }
            }
            store = try await WhoopStore(path: dbPath, pruneUndoOnOpen: false)
            strap.store = store
        }
        try await setDeny(true)
        let cannotNote = await strap.sync()
        XCTAssertEqual(cannotNote, [nil, nil, .cursorNotStored])
        try await setDeny(false)
        let noted = await strap.sync()
        XCTAssertEqual(noted, [.frameMissed])
        // A complete replay cannot clear the retry note while cursor writes fail, so the block stays held.
        try await setDeny(true)
        let complete = try (10..<17).map { try record($0) }
        let kept = await bring(complete, trim: 13, says: 7, to: store)
        XCTAssertEqual(kept, .cursorNotStored)
        try await setDeny(false)
        let cleared = await bring(complete, trim: 13, says: 7, to: store)
        XCTAssertNil(cleared)
    }

    /// The answer to an END got lost, so the strap says it again, and a live event came in between.
    func testAnEndThatIsRepeatedAfterALiveEventIsNoNewBlock() async throws {
        let store = try await WhoopStore.inMemory()
        var told: [UInt32] = []
        let backfiller = Backfiller(store: store, deviceId: "mg", ackTrim: { trim, _ in told.append(trim) })
        backfiller.begin(family: .whoop5)
        for second in 0..<5 { await backfiller.ingest(try record(second)) }
        let end = Self.end(.init(records: [], trim: 1, says: 5))
        await backfiller.ingest(end)
        await backfiller.ingest(Self.framed([48, 1, 10, 0] + Self.le32(start + 9) + [0, 0, 0, 0]))
        await backfiller.ingest(end)
        for second in 5..<10 { await backfiller.ingest(try record(second)) }
        await backfiller.ingest(Self.end(.init(records: [], trim: 2, says: 5)))
        XCTAssertEqual(told, [1, 1, 2])
    }

    /// Type-48 EVENT frames carry no wire provenance distinguishing historical vs live origin, so an ambiguous event
    /// NEVER satisfies a declared non-event frame deficit — neither in older history nor in the newest hour (even with
    /// zero stray bytes and zero corrupt bytes). Only a live event > 1 hour newer alongside a full set of historical
    /// records passes cleanly.
    func testALiveEventDoesNotStandInForALostRecord() async throws {
        let store = try await WhoopStore.inMemory()
        func event(_ second: Int) -> [UInt8] { Self.framed([48, 1, 10, 0] + Self.le32(start + second) + [0, 0, 0, 0]) }
        func records(_ seconds: Range<Int>) throws -> [[UInt8]] { try seconds.map { try record($0 - 7_200) } }
        // Even an older type-48 event has no positive history membership proof, so 4 records + 1 event holds for says: 5.
        var held = [await bring(try records(0..<4) + [event(4 - 7_200)], trim: 1, says: 5, to: store)]
        held.append(await bring(try records(0..<5), trim: 1, says: 5, to: store))
        held.append(await bring(try records(10..<14) + [event(0)], trim: 2, says: 5, to: store))
        held.append(await bring(try records(10..<15), trim: 2, says: 5, to: store))
        held.append(await bring(try records(20..<25) + [event(1)], trim: 3, says: 5, to: store))
        XCTAssertEqual(held, [.frameMissed, nil, .frameMissed, nil, nil])

        // In the newest hour: silent whole-frame loss (4 records + 1 live event 1s newer, ZERO stray bytes),
        // stray bytes, and excess frames ALL hold; only a clean 5-record replay clears the hold.
        let newest = try (0..<4).map { try record($0) }
        held = [await bring(newest + [try record(4)], trim: 4, says: 5, to: store)]
        held.append(await bring(try (10..<14).map { try record($0) } + [event(14)], trim: 5, says: 5, to: store))
        held.append(await bring([try record(10), try record(11), [], try record(12), try record(13), event(14)], trim: 5, says: 5, to: store))
        held.append(await bring(try (10..<15).map { try record($0) } + [event(14)], trim: 5, says: 5, to: store))
        held.append(await bring(try (10..<15).map { try record($0) }, trim: 5, says: 5, to: store))
        XCTAssertEqual(held, [nil, .frameMissed, .frameMissed, .frameMissed, nil])
    }

    /// A record that comes twice in one block is one record, and its beats stand in the store once.
    func testARecordThatComesTwiceInABlockIsStoredOnce() async throws {
        func beats(_ seconds: [Int]) async throws -> [Int] {
            let store = try await WhoopStore.inMemory()
            let backfiller = Backfiller(store: store, deviceId: "mg", ackTrim: { _, _ in })
            backfiller.begin(family: .whoop5)
            for second in seconds { await backfiller.ingest(try record(second)) }
            let answer = await backfiller.take(Self.end(.init(records: [], trim: 1, says: 3)))
            XCTAssertNotNil(answer?.endData)
            return try await store.rrIntervals(deviceId: "mg", from: 0, to: Int.max, limit: 100).map { $0.ts - start }
        }
        let once = try await beats([0, 1, 2]), twice = try await beats([0, 1, 1, 2])
        XCTAssertFalse(once.isEmpty)
        XCTAssertEqual(twice, once)
    }

    /// Bytes that became no frame hold a block, unless the block has every frame that its END says. In front of the START they
    /// can be a block of their own, and there no number helps.
    func testStrayBytesHoldABlockUnlessItHasAllItsFrames() async throws {
        let store = try await WhoopStore.inMemory(), whole = try makeStrap(says: [5, 5, 5], store: store)
        let told = await whole.sync(stray: { $1 >= 0 })
        XCTAssertEqual(told, [nil, nil, nil])

        let silent = try makeStrap(says: [0, 0], store: try await WhoopStore.inMemory())
        let within = await silent.sync(stray: { $0 == 12 && $1 == 3 })
        XCTAssertEqual(within, [nil, .frameMissed], "no number says that the block is whole")
        let counting = try makeStrap(says: [5, 5], store: try await WhoopStore.inMemory())
        let before = await counting.sync(stray: { $0 == 12 && $1 == -1 })
        XCTAssertEqual(before, [nil, .frameMissed])
    }

    /// B1 regression (Gate 2 Blocker #1): block 14 emits NO ACK through repeated loss (even when second 17 is missing
    /// repeatedly) and emits ACK with a complete journal (including second 17) ONLY after a verified complete replay.
    func testRepeatedLossOnBlock14EmitsNoAckUntilVerifiedCompleteReplay() async throws {
        let store = try await WhoopStore.inMemory(), strap = try makeStrap(says: Array(repeating: 5, count: 8), store: store)
        let gone = { (trim: Int, place: Int) in trim == 14 && place == 2 }
        let first = await strap.sync(lost: gone)
        XCTAssertEqual(first, [nil, nil, nil, .frameMissed])
        XCTAssertEqual(strap.blocks.map(\.trim), [14, 15, 16, 17, 18])

        // Second sync with the exact same loss (second 17 still missing) MUST NOT acknowledge block 14.
        let second = await strap.sync(lost: { gone($0, $1) || ($0 == 15 && $1 == 3) })
        XCTAssertEqual(second, [.frameMissed], "block 14 must emit NO ACK through repeated loss")
        XCTAssertEqual(strap.blocks.map(\.trim), [14, 15, 16, 17, 18])

        // Third sync with the same loss still emits NO ACK.
        let third = await strap.sync(lost: gone)
        XCTAssertEqual(third, [.frameMissed], "block 14 stays held on further repeated loss")
        XCTAssertEqual(strap.blocks.map(\.trim), [14, 15, 16, 17, 18])

        // Verified complete replay of block 14 advances block 14 while still catching loss in block 15.
        let fourth = await strap.sync(lost: { $0 == 15 && $1 == 3 })
        XCTAssertEqual(fourth, [nil, .frameMissed])
        XCTAssertEqual(strap.blocks.map(\.trim), [15, 16, 17, 18])

        // Verified complete replay of the rest drains the strap and leaves a complete journal (all 40 seconds).
        let fifth = await strap.sync()
        XCTAssertEqual(fifth, [nil, nil, nil, nil])
        XCTAssertTrue(strap.blocks.isEmpty)
        let all = try await seconds(store)
        XCTAssertEqual(all, Array(0..<40), "journal must be complete including second 17")
    }

    /// A shorter cut that omits observed records or lowers the declared count does NOT clear an unresolved hold.
    /// Only a verified replay carrying equivalent/superset coverage over the unresolved block clears the hold.
    func testWhatCameBehindANewCutDoesNotCountForIt() async throws {
        let store = try await WhoopStore.inMemory()
        func sync(_ seconds: [Int], _ trim: Int, says: Int) async throws -> HistoryHeldReason? {
            await bring(try seconds.map { try record($0) }, trim: trim, says: says, to: store)
        }
        let held = [
            try await sync([20, 21, 22, 23, 24], 1, says: 5),
            try await sync([0, 1, 5, 6], 2, says: 7),
            try await sync([0, 1, 2], 3, says: 5),
            try await sync([0, 1, 3], 3, says: 5),
            try await sync([0, 1, 2, 3, 4], 3, says: 5),
            try await sync([0, 1, 2, 3, 4, 5, 6], 2, says: 7),
        ]
        XCTAssertEqual(held, [nil, .frameMissed, .frameMissed, .frameMissed, .frameMissed, nil])
    }

    /// Unresolved stray bytes (with no matching declared count) always hold and never rest for 100 blocks;
    /// ACK resumes only after a clean replay without stray bytes.
    func testUnresolvedStrayBytesAlwaysHoldUntilCleanReplay() async throws {
        let store = try await WhoopStore.inMemory(), strap = try makeStrap(says: [0, 0, 0], store: store)
        let first = await strap.sync(stray: { $1 >= 0 })
        XCTAssertEqual(first, [.frameMissed])
        let second = await strap.sync(stray: { $1 >= 0 })
        XCTAssertEqual(second, [.frameMissed])
        XCTAssertEqual(strap.blocks.map(\.trim), [11, 12, 13])

        let clean = await strap.sync()
        XCTAssertEqual(clean, [nil, nil, nil])
        XCTAssertTrue(strap.blocks.isEmpty)
    }

    /// While acknowledgement is off the strap sends the same block at every sync. Between two faults it came whole, so the second
    /// one is a new one, and the number is not given up for it.
    func testTwoFaultsWithAWholeCopyBetweenThemAreTwo() async throws {
        let store = try await WhoopStore.inMemory(), strap = try makeStrap(says: [5], store: store)
        var held: [HistoryHeldReason?] = []
        for lost in [nil, 1, nil, 1, nil, 1] as [Int?] { held += await strap.sync(isTold: false, lost: { $1 == lost }) }
        XCTAssertEqual(held, [nil, .frameMissed, nil, .frameMissed, nil, .frameMissed])
    }

    /// What an MG sends while raw data is on: heart rate and movement (v18), light (v26) and ECG (v16) are rows. `keptElsewhere` is for a
    /// caller that keeps some frames for itself, as Android did with the high-rate layouts until 24 December 2026.
    func testABlockWithEveryLayoutOfAnMGIsWhole() async throws {
        let store = try await WhoopStore.inMemory()
        var light = try XCTUnwrap(RawHistoryArchive.frame(hex: "aa015000010035412f1a80ad418401f0a3266aae470100c3c5050068faccfa8dfb46fc8bfd4cfebafedafe6dff56ffd5fffbff37ff6afce5f9d7f8dffa5efc98fddbfe5afe84fe15ff5cff405fb33c50080101006cb67c17"))
        light.replaceSubrange(15..<19, with: Self.le32(start + 1))
        light.replaceSubrange((light.count - 4)..., with: Self.le32(Int(crc32(Array(light[8..<(light.count - 4)])))))
        var ecg = [UInt8](repeating: 0, count: Whoop5Ecg.r16InnerLength)
        ecg[0] = Whoop5Ecg.storedRecordType
        ecg[1] = Whoop5Ecg.r16Revision
        ecg.replaceSubrange(7..<11, with: Self.le32(start + 2))
        ecg[24] = 0xf4; ecg[25] = 0x01                              // 500 samples
        let reading = puffinCommandFrame(cmd: ecg[2], seq: ecg[1], payload: Array(ecg.dropFirst(3)), type: ecg[0])

        let backfiller = Backfiller(store: store, deviceId: "mg", ackTrim: { _, _ in })
        backfiller.begin(family: .whoop5)
        for frame in [try record(0), light, reading] { await backfiller.ingest(frame) }
        backfiller.judge(by: HistoryBasis(clock: nil, oldestUnix: nil, newestUnix: nil, nowUnix: start + 3_600, keptElsewhere: 2))
        let answer = await backfiller.take(Self.end(.init(records: [], trim: 1, says: 5)))
        XCTAssertNotNil(answer?.endData)
        XCTAssertEqual(answer?.found.leftOut.total, 0)
        XCTAssertEqual(answer?.found.readRows["ppgWaveform"], 1)
        XCTAssertEqual(answer?.found.readRows["ecgWaveform"], 1)
        // The number is known now, so one that Android did not keep is missed.
        await backfiller.ingest(try record(3))
        backfiller.judge(by: HistoryBasis(clock: nil, oldestUnix: nil, newestUnix: nil, nowUnix: start + 3_600, keptElsewhere: 1))
        let short = await backfiller.take(Self.end(.init(records: [], trim: 2, says: 3)))
        XCTAssertEqual(short?.heldBecause, .frameMissed)
    }

    /// When a block declares a frame count (`says > 0`) and the caller omits `keptElsewhere`, completeness cannot
    /// be verified so the core holds fail-closed until `keptElsewhere` is reported and the same unresolved block
    /// completes.
    func testDeclaredCountWithoutCallerKeptCountHoldsFailClosed() async throws {
        let backfiller = Backfiller(store: try await WhoopStore.inMemory(), deviceId: "mg", ackTrim: { _, _ in })
        backfiller.begin(family: .whoop5)
        for second in 0..<5 { await backfiller.ingest(try record(10 + second)) }
        backfiller.judge(by: HistoryBasis(clock: nil, oldestUnix: nil, newestUnix: nil, nowUnix: start + 3_600))
        let uncounted = await backfiller.take(Self.end(.init(records: [], trim: 1, says: 5)))
        XCTAssertEqual(uncounted?.heldBecause, .frameMissed)

        // A disjoint later END (trim: 2) cannot clear the unresolved hold on trim: 1.
        backfiller.begin(family: .whoop5)
        for second in 0..<5 { await backfiller.ingest(try record(20 + second)) }
        backfiller.judge(by: HistoryBasis(clock: nil, oldestUnix: nil, newestUnix: nil, nowUnix: start + 3_600, keptElsewhere: 0))
        let laterClean = await backfiller.take(Self.end(.init(records: [], trim: 2, says: 5)))
        XCTAssertEqual(laterClean?.heldBecause, .frameMissed)

        // Replaying the unresolved block (trim: 1) with keptElsewhere == 0 clears the hold.
        backfiller.begin(family: .whoop5)
        for second in 0..<5 { await backfiller.ingest(try record(10 + second)) }
        backfiller.judge(by: HistoryBasis(clock: nil, oldestUnix: nil, newestUnix: nil, nowUnix: start + 3_600, keptElsewhere: 0))
        let verified = await backfiller.take(Self.end(.init(records: [], trim: 1, says: 5)))
        XCTAssertNil(verified?.heldBecause)
    }

    /// R1 counterexample suite across BOTH WHOOP 4 and WHOOP 5/MG through actual `ackTrim` callbacks and durable store:
    ///  1. 4 intact historical records + 1 live type-48 event 1s newer (zero stray, zero corrupt) vs says: 5 -> 0 cursor, 0 ACK.
    ///  2. Repeated incomplete loss (4+1 twice) -> 0 cursor, 0 ACK, bounded retry stops sync.
    ///  3. Changed END (same trim token with changed declared count or timestamp, both while held and after an accepted END) -> 0 ACK.
    ///  4. Later clean END (different trim token + 5 disjoint clean records) while prior hold active -> 0 cursor, 0 ACK.
    ///  5. Verified complete replay of all 5 historical records -> clears persisted hold, advances cursor, emits exact ACK.
    func testR1CounterexamplesForBothWhoop4AndWhoop5HoldUntilCompleteReplay() async throws {
        func whoop4Record(_ second: Int) -> [UInt8] {
            var payload = [UInt8](repeating: 0, count: 73)
            payload.replaceSubrange(4..<8, with: Self.le32(start + second))
            payload[71] = 64
            return frameFromPayload(payload, type: 47, seq: 25)
        }
        func makeRecord(_ second: Int, family: DeviceFamily) throws -> [UInt8] {
            family == .whoop5 ? try record(second) : whoop4Record(second)
        }
        func makeEvent(_ second: Int, family: DeviceFamily) -> [UInt8] {
            family == .whoop5
                ? Self.framed([48, 1, 10, 0] + Self.le32(start + second) + [0, 0, 0, 0])
                : frameFromPayload([0] + Self.le32(start + second), type: 48, seq: 1, cmd: 10)
        }
        func makeStart(family: DeviceFamily) -> [UInt8] {
            family == .whoop5 ? Self.framed([49, 0, 1, 0]) : frameFromPayload([], type: 49, seq: 0, cmd: 1)
        }
        func makeEnd(trim: Int, says: Int, unix: Int = 1_780_000_000, family: DeviceFamily) -> [UInt8] {
            family == .whoop5
                ? Self.framed([49, 0, 2] + Self.le32(unix) + [0, 0] + Self.le32(says) + Self.le32(trim) + [1, 2, 3, 4])
                : frameFromPayload(Self.le32(unix) + [0, 0] + Self.le32(says) + Self.le32(trim) + [1, 2, 3, 4], type: 49, seq: 0, cmd: 2)
        }

        for family in [DeviceFamily.whoop4, DeviceFamily.whoop5] {
            let device = family == .whoop5 ? "r1-w5" : "r1-w4"
            let store = try await WhoopStore.inMemory()
            var acked: [(UInt32, [UInt8])] = []
            let fourPlusOne = try (0..<4).map { try makeRecord($0, family: family) } + [makeEvent(4, family: family)]
            let end12 = makeEnd(trim: 12, says: 5, unix: 1_780_000_000, family: family)

            // 1. Silent whole-frame loss masked by live type-48 event 1s newer (zero stray, zero corrupt).
            let bf1 = Backfiller(store: store, deviceId: device, ackTrim: { trim, data in acked.append((trim, data)) })
            bf1.begin(family: family)
            await bf1.ingest(makeStart(family: family))
            for frame in fourPlusOne { await bf1.ingest(frame) }
            let ans1 = await bf1.take(end12)
            XCTAssertEqual(ans1?.heldBecause, .frameMissed, "\(family): 4+1 live event must hold")
            XCTAssertTrue(acked.isEmpty, "\(family): 0 ACK on 4+1")
            let trimAfter1 = try await store.cursor(WhoopStore.strapTrimCursor)
            XCTAssertNil(trimAfter1, "\(family): 0 cursor advance on 4+1")
            let persistedHold1 = try await store.cursor("strap_asked_block:\(device)")
            XCTAssertNotEqual(persistedHold1 ?? 0, 0, "\(family): unresolved hold must persist")

            // 2. Repeated incomplete loss (same 4+1 block twice) -> 0 ACK, bounded retry stops sync.
            let bf2 = Backfiller(store: store, deviceId: device, ackTrim: { trim, data in acked.append((trim, data)) })
            bf2.begin(family: family)
            await bf2.ingest(makeStart(family: family))
            for frame in fourPlusOne { await bf2.ingest(frame) }
            let ans2 = await bf2.take(end12)
            XCTAssertEqual(ans2?.heldBecause, .frameMissed, "\(family): repeated 4+1 must stay held")
            XCTAssertFalse(bf2.isBackfilling, "\(family): bounded retry must stop sync cleanly")
            XCTAssertTrue(acked.isEmpty, "\(family): 0 ACK on repeated 4+1")

            // 3a. Changed END while hold is active (same trim token, weakened says: 4 or changed unix) -> 0 ACK.
            for changedEnd in [
                makeEnd(trim: 12, says: 4, unix: 1_780_000_000, family: family),
                makeEnd(trim: 12, says: 5, unix: 1_780_000_060, family: family),
            ] {
                let bfChanged = Backfiller(store: store, deviceId: device, ackTrim: { trim, data in acked.append((trim, data)) })
                bfChanged.begin(family: family)
                await bfChanged.ingest(makeStart(family: family))
                for second in 0..<4 { await bfChanged.ingest(try makeRecord(second, family: family)) }
                let ansChanged = await bfChanged.take(changedEnd)
                XCTAssertEqual(ansChanged?.heldBecause, .frameMissed, "\(family): changed END must not clear hold")
                XCTAssertTrue(acked.isEmpty, "\(family): 0 ACK on changed END")
            }

            // 4. Later clean END (different trim token 13 + 5 clean disjoint records) while hold on 12 is active -> 0 ACK.
            let bfLater = Backfiller(store: store, deviceId: device, ackTrim: { trim, data in acked.append((trim, data)) })
            bfLater.begin(family: family)
            await bfLater.ingest(makeStart(family: family))
            for second in 10..<15 { await bfLater.ingest(try makeRecord(second, family: family)) }
            let ansLater = await bfLater.take(makeEnd(trim: 13, says: 5, unix: 1_780_000_120, family: family))
            XCTAssertEqual(ansLater?.heldBecause, .frameMissed, "\(family): later clean END must not clear prior hold")
            XCTAssertTrue(acked.isEmpty, "\(family): 0 ACK on later clean END")
            let trimAfterLater = try await store.cursor(WhoopStore.strapTrimCursor)
            XCTAssertNil(trimAfterLater, "\(family): 0 cursor advance on later clean END")

            // 5. Verified complete replay of all 5 historical records for trim 12 -> clears hold, advances cursor, emits exact ACK.
            let bfComplete = Backfiller(store: store, deviceId: device, ackTrim: { trim, data in acked.append((trim, data)) })
            bfComplete.begin(family: family)
            await bfComplete.ingest(makeStart(family: family))
            for second in 0..<5 { await bfComplete.ingest(try makeRecord(second, family: family)) }
            let ansComplete = await bfComplete.take(end12)
            XCTAssertNil(ansComplete?.heldBecause, "\(family): verified 5-record replay must pass")
            XCTAssertEqual(acked.count, 1, "\(family): exact 1 ACK on verified replay")
            XCTAssertEqual(acked.first?.0, 12, "\(family): exact trim cursor 12")
            XCTAssertEqual(acked.first?.1, Self.le32(12) + [1, 2, 3, 4], "\(family): exact 8-byte END token")
            let trimAfterComplete = try await store.cursor(WhoopStore.strapTrimCursor)
            XCTAssertEqual(trimAfterComplete, 12, "\(family): strap_trim cursor advances to 12")
            let clearedHold = try await store.cursor("strap_asked_block:\(device)")
            XCTAssertEqual(clearedHold, 0, "\(family): persisted hold cleared only after durable replay + receipt")

            // 3b. Changed END right after an accepted END in the same session (same trim token, changed says or unix) -> NOT waived as repeat!
            let ansChangedRepeatCount = await bfComplete.take(makeEnd(trim: 12, says: 6, unix: 1_780_000_000, family: family))
            XCTAssertEqual(ansChangedRepeatCount?.heldBecause, .frameMissed, "\(family): changed count repeat must not be waived")
            XCTAssertEqual(acked.count, 1, "\(family): 0 extra ACK on changed repeat END")

            let freshStore = try await WhoopStore.inMemory()
            let bfComplete2 = Backfiller(store: freshStore, deviceId: device, ackTrim: { trim, data in acked.append((trim, data)) })
            bfComplete2.begin(family: family)
            await bfComplete2.ingest(makeStart(family: family))
            for second in 0..<5 { await bfComplete2.ingest(try makeRecord(second, family: family)) }
            let ansComplete2 = await bfComplete2.take(end12)
            XCTAssertNil(ansComplete2?.heldBecause)
            let ansChangedRepeatTime = await bfComplete2.take(makeEnd(trim: 12, says: 5, unix: 1_780_000_060, family: family))
            XCTAssertEqual(ansChangedRepeatTime?.heldBecause, .frameMissed, "\(family): changed unix repeat must not be waived")
            XCTAssertEqual(acked.count, 2, "\(family): 0 extra ACK on changed timestamp repeat END")
        }
    }

    /// Build 9 MG hardware structure (30 records + 55 console frames + 3 intact DATA_05 type-48 events with
    /// eventTime <= newestRecordTime, declared 88):
    ///  1. Persisted Build-7-style hold (`origin = .unknown`, `endUnix = T1`) holds with 30 anchors persisted.
    ///  2. Replaying the complete 88-frame block on `.dataChannel` with refreshed `endUnix = T2 != T1` clears the
    ///     persisted hold after durable receipt + cursor commit, emits exact ACK, and allows the next block to pass.
    ///  3. Interleaved live `EVENT_04` double-tap mid-block causes zero false excess on a complete 88-frame block
    ///     (and stays out of `rawBatches`), while 87 `DATA_05` frames + 1 `EVENT_04` event (even old) still holds.
    func testBuild9MgObserved88FrameStructureClearsPersistedHoldWithRefreshedEndUnixAndInterleavedLive04() async throws {
        func makeConsole(_ index: Int, unix: Int) -> [UInt8] {
            Self.framed([50, UInt8(index & 0xFF), 2, 0] + Self.le32(unix) + [0, 0, 4, 0, 1, 0x6F, 0x6B, UInt8(index & 0xFF), 0x0A])
        }
        func makeEvent(kind: UInt8, seq: UInt8, unix: Int) -> [UInt8] {
            Self.framed([48, seq, kind, 0] + Self.le32(unix) + [0, 0, 0, 0])
        }
        func makeEnd(trim: Int, says: Int, unix: Int) -> [UInt8] {
            Self.framed([49, 0, 2] + Self.le32(unix) + [0, 0] + Self.le32(says) + Self.le32(trim) + [1, 2, 3, 4])
        }

        let store = try await WhoopStore.inMemory()
        var acked: [(UInt32, [UInt8])] = []
        let t1 = start + 1_800
        let t2 = t1 + 120
        let startFrame = Self.framed([49, 0, 1, 0])

        let block1Records = try (0..<30).map { try record($0) }
        let block1Consoles = (0..<55).map { makeConsole($0, unix: start + $0) }
        // Exact observed MG kinds (123, 3, 63) with eventTime <= newestRecordTime (start + 29).
        let block1Events = [
            makeEvent(kind: 123, seq: 1, unix: start + 5),
            makeEvent(kind: 3, seq: 2, unix: start + 12),
            makeEvent(kind: 63, seq: 3, unix: start + 29),
        ]
        let block1All88 = block1Records + block1Consoles + block1Events
        XCTAssertEqual(block1All88.count, 88)

        // 1. Seed a Build-7-style persisted hold (`origin = .unknown`, `endUnix = T1`, `declared = 88`, 30 anchors).
        let seedBf = Backfiller(store: store, deviceId: "mg", ackTrim: { trim, data in acked.append((trim, data)) })
        seedBf.begin(family: .whoop5)
        await seedBf.ingest(startFrame)
        for frame in block1All88 { await seedBf.ingest(frame) }
        let seedAns = await seedBf.take(makeEnd(trim: 101, says: 88, unix: t1))
        XCTAssertEqual(seedAns?.heldBecause, .frameMissed, "origin=.unknown must hold and seed Build-7-style persisted hold")
        XCTAssertTrue(acked.isEmpty)
        let trimAfterSeed = try await store.cursor(WhoopStore.strapTrimCursor)
        XCTAssertNil(trimAfterSeed)
        let holdAfterSeed = try await store.cursor("strap_asked_block:mg")
        XCTAssertNotEqual(holdAfterSeed ?? 0, 0)

        // 2. Replay the complete 88-frame block with `origin = .dataChannel` and refreshed `endUnix = T2 != T1`.
        let replayBf = Backfiller(store: store, deviceId: "mg", ackTrim: { trim, data in acked.append((trim, data)) },
                                  enableRawCapture: true)
        replayBf.begin(family: .whoop5)
        await replayBf.ingest(startFrame, origin: .dataChannel)
        for frame in block1All88 { await replayBf.ingest(frame, origin: .dataChannel) }
        let replayAns = await replayBf.take(makeEnd(trim: 101, says: 88, unix: t2), origin: .dataChannel)
        XCTAssertNil(replayAns?.heldBecause, "complete DATA_05 88-frame replay with refreshed endUnix must clear persisted hold")
        XCTAssertEqual(replayAns?.endData, (Self.le32(101) + [1, 2, 3, 4]).hexLower)
        XCTAssertEqual(acked.count, 1)
        XCTAssertEqual(acked.first?.0, 101)
        let trimAfterReplay = try await store.cursor(WhoopStore.strapTrimCursor)
        XCTAssertEqual(trimAfterReplay, 101)
        let holdAfterReplay = try await store.cursor("strap_asked_block:mg")
        XCTAssertEqual(holdAfterReplay, 0, "persisted hold must clear after durable receipt + cursor commit")

        // Next block (block 2) with interleaved live EVENT_04 DOUBLE_TAP (kind 14) mid-block -> 0 false excess, PASSES!
        let block2Records = try (40..<70).map { try record($0) }
        let block2Consoles = (55..<110).map { makeConsole($0, unix: start + 40 + ($0 - 55)) }
        let block2Events = [
            makeEvent(kind: 123, seq: 11, unix: start + 45),
            makeEvent(kind: 3, seq: 12, unix: start + 52),
            makeEvent(kind: 63, seq: 13, unix: start + 69),
        ]
        let liveDoubleTap = makeEvent(kind: 14, seq: 99, unix: t2 + 10)
        await replayBf.ingest(startFrame, origin: .dataChannel)
        for frame in block2Records { await replayBf.ingest(frame, origin: .dataChannel) }
        await replayBf.ingest(liveDoubleTap, origin: .eventChannel)
        for frame in block2Consoles + block2Events { await replayBf.ingest(frame, origin: .dataChannel) }
        let block2Ans = await replayBf.take(makeEnd(trim: 102, says: 88, unix: t2 + 15), origin: .dataChannel)
        XCTAssertNil(block2Ans?.heldBecause, "interleaved live EVENT_04 double-tap must not cause false excess")
        XCTAssertEqual(acked.count, 2)
        XCTAssertEqual(acked.last?.0, 102)
        #if canImport(Compression)
        let rawBatches = try await store.pendingRawBatches(limit: 10)
        XCTAssertEqual(rawBatches.count, 2)
        XCTAssertEqual(rawBatches.map(\.frameCount), [88, 88], "DATA_05 historical events stay in rawBatches while EVENT_04 live events are excluded")
        #endif

        // 3. Deficit: 87 DATA_05 frames (1 missing record) + 1 EVENT_04 event (even with old historical timestamp <= newestRecord) -> HOLDS!
        let block3Records = try (80..<109).map { try record($0) } // 29 records (1 missing)
        let block3Consoles = (110..<165).map { makeConsole($0, unix: start + 80 + ($0 - 110)) }
        let block3Events = [
            makeEvent(kind: 123, seq: 21, unix: start + 85),
            makeEvent(kind: 3, seq: 22, unix: start + 92),
            makeEvent(kind: 63, seq: 23, unix: start + 105),
        ]
        let oldEventOn04 = makeEvent(kind: 29, seq: 77, unix: start + 81)
        await replayBf.ingest(startFrame, origin: .dataChannel)
        for frame in block3Records + block3Consoles + block3Events { await replayBf.ingest(frame, origin: .dataChannel) }
        await replayBf.ingest(oldEventOn04, origin: .eventChannel)
        let block3Ans = await replayBf.take(makeEnd(trim: 103, says: 88, unix: t2 + 30), origin: .dataChannel)
        XCTAssertEqual(block3Ans?.heldBecause, .frameMissed, "EVENT_04 event must never fill a missing record deficit")
        XCTAssertEqual(acked.count, 2, "0 ACK emitted for 87+1 EVENT_04 deficit")
        let trimAfterDeficit = try await store.cursor(WhoopStore.strapTrimCursor)
        XCTAssertEqual(trimAfterDeficit, 102, "strap_trim must stay at 102")
    }

    /// Build 9 R1 defense-in-depth invariants across BOTH WHOOP 4 and WHOOP 5/MG:
    ///  - Fresh DATA_05 event (`newestRecord + 1s`, `endUnix = newestRecord + 2s`) still holds (`4+1` deficit AND `5+1` excess).
    ///  - Non-DATA origins (`.unknown`, `.commandChannel`, `.auxChannel`) earn 0 credit even with `eventTime <= newestRecordTime`.
    ///  - Cross-channel duplicate (same event on `EVENT_04` and `DATA_05`, in either order, even with differing seq) earns 0 credit.
    ///  - Trailing historical event on `DATA_05` (`eventTime = newestRecord + 10s`, `endUnix = eventTime + 120s`) passes.
    ///  - Same-token persisted hold with weakened declaration (`declared = 87` vs `88`) or missing anchor record stays held.
    ///  - Event-only block (`newestRecordTime == nil`) stays held; live `EVENT_04` between identical ENDs preserves repeat waiver.
    func testBuild9ProvenanceAndR1DefenseInDepthAcrossBothWhoop4AndWhoop5() async throws {
        func whoop4Record(_ second: Int) -> [UInt8] {
            var payload = [UInt8](repeating: 0, count: 73)
            payload.replaceSubrange(4..<8, with: Self.le32(start + second))
            payload[71] = 64
            return frameFromPayload(payload, type: 47, seq: 25)
        }
        func makeRecord(_ second: Int, family: DeviceFamily) throws -> [UInt8] {
            family == .whoop5 ? try record(second) : whoop4Record(second)
        }
        func makeEvent(kind: UInt8 = 10, seq: UInt8 = 1, unix: Int, family: DeviceFamily) -> [UInt8] {
            family == .whoop5
                ? Self.framed([48, seq, kind, 0] + Self.le32(unix) + [0, 0, 0, 0])
                : frameFromPayload([0] + Self.le32(unix), type: 48, seq: seq, cmd: kind)
        }
        func makeStart(family: DeviceFamily) -> [UInt8] {
            family == .whoop5 ? Self.framed([49, 0, 1, 0]) : frameFromPayload([], type: 49, seq: 0, cmd: 1)
        }
        func makeEnd(trim: Int, says: Int, unix: Int, family: DeviceFamily) -> [UInt8] {
            family == .whoop5
                ? Self.framed([49, 0, 2] + Self.le32(unix) + [0, 0] + Self.le32(says) + Self.le32(trim) + [1, 2, 3, 4])
                : frameFromPayload(Self.le32(unix) + [0, 0] + Self.le32(says) + Self.le32(trim) + [1, 2, 3, 4], type: 49, seq: 0, cmd: 2)
        }

        for family in [DeviceFamily.whoop4, DeviceFamily.whoop5] {
            let label = family == .whoop5 ? "whoop5" : "whoop4"

            // 1. Fresh DATA_05 event (newestRecord + 1s, endUnix = newestRecord + 2s): 4+1 DATA_05 credits 1:1 and PASSES,
            // while 5+1 DATA_05 STILL HOLDS as excess.
            do {
                let store = try await WhoopStore.inMemory()
                var acks = 0
                let bf = Backfiller(store: store, deviceId: label, ackTrim: { _, _ in acks += 1 })
                bf.begin(family: family)
                await bf.ingest(makeStart(family: family), origin: .dataChannel)
                for s in 0..<4 { await bf.ingest(try makeRecord(s, family: family), origin: .dataChannel) }
                await bf.ingest(makeEvent(unix: start + 4, family: family), origin: .dataChannel)
                let deficitAns = await bf.take(makeEnd(trim: 20, says: 5, unix: start + 5, family: family), origin: .dataChannel)
                XCTAssertNil(deficitAns?.heldBecause, "\(label): 4+1 intact DATA_05 event credits 1:1")
                XCTAssertEqual(acks, 1)

                let storeExcess = try await WhoopStore.inMemory()
                var excessAcks = 0
                let bfExcess = Backfiller(store: storeExcess, deviceId: label, ackTrim: { _, _ in excessAcks += 1 })
                bfExcess.begin(family: family)
                await bfExcess.ingest(makeStart(family: family), origin: .dataChannel)
                for s in 0..<5 { await bfExcess.ingest(try makeRecord(s, family: family), origin: .dataChannel) }
                await bfExcess.ingest(makeEvent(unix: start + 5, family: family), origin: .dataChannel)
                let excessAns = await bfExcess.take(makeEnd(trim: 21, says: 5, unix: start + 6, family: family), origin: .dataChannel)
                XCTAssertEqual(excessAns?.heldBecause, .frameMissed, "\(label): 5+1 DATA_05 event must still hold as excess")
                XCTAssertEqual(excessAcks, 0)
            }

            // 2. Non-DATA origins (.unknown, .commandChannel, .auxChannel) with eventTime <= newestRecordTime -> MUST HOLD.
            for badOrigin in [StrapFrameOrigin.unknown, .commandChannel, .auxChannel] {
                let store = try await WhoopStore.inMemory()
                var acks = 0
                let bf = Backfiller(store: store, deviceId: label, ackTrim: { _, _ in acks += 1 })
                bf.begin(family: family)
                await bf.ingest(makeStart(family: family), origin: .dataChannel)
                for s in 0..<4 { await bf.ingest(try makeRecord(s, family: family), origin: .dataChannel) }
                await bf.ingest(makeEvent(unix: start + 2, family: family), origin: badOrigin)
                let ans = await bf.take(makeEnd(trim: 22, says: 5, unix: start + 600, family: family), origin: .dataChannel)
                XCTAssertEqual(ans?.heldBecause, .frameMissed, "\(label): \(badOrigin) event must earn 0 credit")
                XCTAssertEqual(acks, 0)
            }

            // 3. Caught-up event mirrored on EVENT_04 and DATA_05 (differing seq, both orders): DATA_05 copy credits once,
            // EVENT_04 stays excluded (0 false excess) -> PASSES!
            for event04First in [true, false] {
                let store = try await WhoopStore.inMemory()
                var acks = 0
                let bf = Backfiller(store: store, deviceId: label, ackTrim: { _, _ in acks += 1 })
                bf.begin(family: family)
                await bf.ingest(makeStart(family: family), origin: .dataChannel)
                for s in 0..<4 { await bf.ingest(try makeRecord(s, family: family), origin: .dataChannel) }
                let evOn04 = makeEvent(kind: 14, seq: 1, unix: start + 2, family: family)
                let evOn05 = makeEvent(kind: 14, seq: 2, unix: start + 2, family: family)
                if event04First {
                    await bf.ingest(evOn04, origin: .eventChannel)
                    await bf.ingest(evOn05, origin: .dataChannel)
                } else {
                    await bf.ingest(evOn05, origin: .dataChannel)
                    await bf.ingest(evOn04, origin: .eventChannel)
                }
                let ans = await bf.take(makeEnd(trim: 23, says: 5, unix: start + 600, family: family), origin: .dataChannel)
                XCTAssertNil(ans?.heldBecause, "\(label): caught-up mirrored DATA_05 event (04First=\(event04First)) must credit once")
                XCTAssertEqual(acks, 1)
            }

            // 4. Trailing historical event on DATA_05 (eventTime = newestRecord + 10s, endUnix = eventTime + 120s) -> PASSES!
            do {
                let store = try await WhoopStore.inMemory()
                var acks = 0
                let bf = Backfiller(store: store, deviceId: label, ackTrim: { _, _ in acks += 1 })
                bf.begin(family: family)
                await bf.ingest(makeStart(family: family), origin: .dataChannel)
                for s in 0..<4 { await bf.ingest(try makeRecord(s, family: family), origin: .dataChannel) }
                let trailingEvTime = start + 3 + 10
                await bf.ingest(makeEvent(kind: 63, seq: 5, unix: trailingEvTime, family: family), origin: .dataChannel)
                let ans = await bf.take(makeEnd(trim: 24, says: 5, unix: trailingEvTime + 120, family: family), origin: .dataChannel)
                XCTAssertNil(ans?.heldBecause, "\(label): trailing historical DATA_05 event cut >=60s before endUnix must pass")
                XCTAssertEqual(acks, 1)
            }

            // 5. Same-token persisted hold with weakened declaration (declared=4 vs prior 5) or missing anchor -> MUST HOLD.
            do {
                let store = try await WhoopStore.inMemory()
                var acks = 0
                let bf1 = Backfiller(store: store, deviceId: label, ackTrim: { _, _ in acks += 1 })
                bf1.begin(family: family)
                await bf1.ingest(makeStart(family: family), origin: .dataChannel)
                for s in 0..<4 { await bf1.ingest(try makeRecord(s, family: family), origin: .dataChannel) }
                let holdAns = await bf1.take(makeEnd(trim: 25, says: 5, unix: start + 500, family: family), origin: .dataChannel)
                XCTAssertEqual(holdAns?.heldBecause, .frameMissed)

                // Weakened declaration (4 vs prior 5) with refreshed endUnix -> MUST HOLD.
                let bfWeak = Backfiller(store: store, deviceId: label, ackTrim: { _, _ in acks += 1 })
                bfWeak.begin(family: family)
                await bfWeak.ingest(makeStart(family: family), origin: .dataChannel)
                for s in 0..<4 { await bfWeak.ingest(try makeRecord(s, family: family), origin: .dataChannel) }
                let weakAns = await bfWeak.take(makeEnd(trim: 25, says: 4, unix: start + 560, family: family), origin: .dataChannel)
                XCTAssertEqual(weakAns?.heldBecause, .frameMissed, "\(label): weakened same-token declaration must hold")

                // Missing prior anchor (substituted record 99 in place of anchor 0) with says=5, refreshed endUnix -> MUST HOLD.
                let bfMissingAnchor = Backfiller(store: store, deviceId: label, ackTrim: { _, _ in acks += 1 })
                bfMissingAnchor.begin(family: family)
                await bfMissingAnchor.ingest(makeStart(family: family), origin: .dataChannel)
                for s in [1, 2, 3, 99] { await bfMissingAnchor.ingest(try makeRecord(s, family: family), origin: .dataChannel) }
                await bfMissingAnchor.ingest(makeEvent(kind: 63, seq: 6, unix: start + 2, family: family), origin: .dataChannel)
                let anchorAns = await bfMissingAnchor.take(makeEnd(trim: 25, says: 5, unix: start + 620, family: family), origin: .dataChannel)
                XCTAssertEqual(anchorAns?.heldBecause, .frameMissed, "\(label): missing prior anchor record must hold")
                XCTAssertEqual(acks, 0)
            }

            // 6. Recordless event-only block: DATA_05 passes 1:1 (off-wrist charging block), while .unknown MUST HOLD.
            do {
                let store = try await WhoopStore.inMemory()
                var acks = 0
                let bf = Backfiller(store: store, deviceId: label, ackTrim: { _, _ in acks += 1 })
                bf.begin(family: family)
                await bf.ingest(makeStart(family: family), origin: .dataChannel)
                await bf.ingest(makeEvent(kind: 3, seq: 1, unix: start + 1, family: family), origin: .dataChannel)
                let ans = await bf.take(makeEnd(trim: 26, says: 1, unix: start + 600, family: family), origin: .dataChannel)
                XCTAssertNil(ans?.heldBecause, "\(label): recordless event-only DATA_05 block must pass 1:1")
                XCTAssertEqual(acks, 1)

                let storeUnknown = try await WhoopStore.inMemory()
                var unknownAcks = 0
                let bfUnknown = Backfiller(store: storeUnknown, deviceId: label, ackTrim: { _, _ in unknownAcks += 1 })
                bfUnknown.begin(family: family)
                await bfUnknown.ingest(makeStart(family: family), origin: .dataChannel)
                await bfUnknown.ingest(makeEvent(kind: 3, seq: 1, unix: start + 1, family: family), origin: .unknown)
                let unknownAns = await bfUnknown.take(makeEnd(trim: 26, says: 1, unix: start + 600, family: family), origin: .dataChannel)
                XCTAssertEqual(unknownAns?.heldBecause, .frameMissed, "\(label): recordless .unknown event-only block must hold")
                XCTAssertEqual(unknownAcks, 0)
            }

            // 7. Live EVENT_04 double-tap between two identical accepted ENDs does not break repeat-END waiver.
            do {
                let store = try await WhoopStore.inMemory()
                var acks: [UInt32] = []
                let bf = Backfiller(store: store, deviceId: label, ackTrim: { trim, _ in acks.append(trim) })
                bf.begin(family: family)
                let end27 = makeEnd(trim: 27, says: 5, unix: start + 600, family: family)
                for s in 0..<5 { await bf.ingest(try makeRecord(s, family: family), origin: .dataChannel) }
                let firstEnd = await bf.take(end27, origin: .dataChannel)
                XCTAssertNil(firstEnd?.heldBecause)
                await bf.ingest(makeEvent(kind: 14, seq: 9, unix: start + 605, family: family), origin: .eventChannel)
                let repeatEnd = await bf.take(end27, origin: .dataChannel)
                XCTAssertNil(repeatEnd?.heldBecause, "\(label): live EVENT_04 between identical ENDs must not disrupt repeat waiver")
                XCTAssertEqual(acks, [27, 27])
            }
        }
    }

    /// Build 9 Review Blocker 1 regression:
    /// A complete 88-frame DATA_05 block (30 records + 55 console + 3 historical events) PLUS 1 CRC-damaged
    /// EVENT_04 frame MUST hold as `.frameBroken` (0 ACKs, damaged frame archived) WITHOUT inflating persisted
    /// `strap_asked_min` from 88 to 89. After restarting `Backfiller`, a clean 88-frame DATA_05 replay clears
    /// the persisted hold, emits 1 ACK, and allows Block 2 to pass — both from a fresh hold and on a refreshed-time
    /// retry against an existing Build-7-style 88 hold.
    func testBuild9DamagedLive04BesideComplete88FrameBlockHoldsWithoutInflatingMinExpectedFrames() async throws {
        func makeConsole(_ index: Int, unix: Int) -> [UInt8] {
            Self.framed([50, UInt8(index & 0xFF), 2, 0] + Self.le32(unix) + [0, 0, 4, 0, 1, 0x6F, 0x6B, UInt8(index & 0xFF), 0x0A])
        }
        func makeEvent(kind: UInt8, seq: UInt8, unix: Int) -> [UInt8] {
            Self.framed([48, seq, kind, 0] + Self.le32(unix) + [0, 0, 0, 0])
        }
        func makeEnd(trim: Int, says: Int, unix: Int) -> [UInt8] {
            Self.framed([49, 0, 2] + Self.le32(unix) + [0, 0] + Self.le32(says) + Self.le32(trim) + [1, 2, 3, 4])
        }
        func corruptCrc(_ frame: [UInt8]) -> [UInt8] {
            var bad = frame
            bad[bad.count - 1] ^= 0xFF
            return bad
        }

        let startFrame = Self.framed([49, 0, 1, 0])
        let block1Records = try (0..<30).map { try record($0) }
        let block1Consoles = (0..<55).map { makeConsole($0, unix: start + $0) }
        let block1Events = [
            makeEvent(kind: 123, seq: 1, unix: start + 5),
            makeEvent(kind: 3, seq: 2, unix: start + 12),
            makeEvent(kind: 63, seq: 3, unix: start + 29),
        ]
        let all88 = block1Records + block1Consoles + block1Events
        let block2Records = try (40..<45).map { try record($0) }
        let damaged04 = corruptCrc(makeEvent(kind: 14, seq: 99, unix: start + 1_805))

        for preSeedBuild7Hold in [false, true] {
            let store = try await WhoopStore.inMemory()
            var acked: [UInt32] = []
            var archived: [[UInt8]] = []

            if preSeedBuild7Hold {
                let seedBf = Backfiller(store: store, deviceId: "mg", ackTrim: { trim, _ in acked.append(trim) },
                                        rejectedSink: { frames, _, _ in archived.append(contentsOf: frames); return true })
                seedBf.begin(family: .whoop5)
                await seedBf.ingest(startFrame)
                for f in all88 { await seedBf.ingest(f) }
                let seedAns = await seedBf.take(makeEnd(trim: 301, says: 88, unix: start + 1_800))
                XCTAssertEqual(seedAns?.heldBecause, .frameMissed)
                XCTAssertTrue(acked.isEmpty)
            }

            // Complete 88-frame DATA_05 + 1 CRC-damaged EVENT_04 -> frameBroken, 0 ACKs, archived, persisted min == 88 (NOT 89).
            let bfBroken = Backfiller(store: store, deviceId: "mg", ackTrim: { trim, _ in acked.append(trim) },
                                      rejectedSink: { frames, _, _ in archived.append(contentsOf: frames); return true })
            bfBroken.begin(family: .whoop5)
            await bfBroken.ingest(startFrame, origin: .dataChannel)
            for f in block1Records { await bfBroken.ingest(f, origin: .dataChannel) }
            await bfBroken.ingest(damaged04, origin: .eventChannel)
            for f in block1Consoles + block1Events { await bfBroken.ingest(f, origin: .dataChannel) }
            let brokenAns = await bfBroken.take(makeEnd(trim: 301, says: 88, unix: start + 1_860), origin: .dataChannel)
            XCTAssertEqual(brokenAns?.heldBecause, .frameBroken, "preSeed=\(preSeedBuild7Hold): damaged 04 must hold as frameBroken")
            XCTAssertTrue(acked.isEmpty, "preSeed=\(preSeedBuild7Hold): 0 ACKs on damaged 04")
            XCTAssertTrue(archived.contains(damaged04), "preSeed=\(preSeedBuild7Hold): damaged 04 must be archived")
            let persistedMin = try await store.cursor("strap_asked_min:mg")
            XCTAssertEqual(persistedMin, 88, "preSeed=\(preSeedBuild7Hold): persisted minExpectedFrames must stay capped at declared 88")

            // Restart Backfiller (fresh instance over same store): clean 88-frame DATA_05 clears hold, emits 1 ACK, Block 2 passes!
            let bfClean = Backfiller(store: store, deviceId: "mg", ackTrim: { trim, _ in acked.append(trim) },
                                     rejectedSink: { frames, _, _ in archived.append(contentsOf: frames); return true })
            bfClean.begin(family: .whoop5)
            await bfClean.ingest(startFrame, origin: .dataChannel)
            for f in all88 { await bfClean.ingest(f, origin: .dataChannel) }
            let cleanAns = await bfClean.take(makeEnd(trim: 301, says: 88, unix: start + 1_920), origin: .dataChannel)
            XCTAssertNil(cleanAns?.heldBecause, "preSeed=\(preSeedBuild7Hold): clean 88-frame replay must clear hold after restart")
            XCTAssertEqual(acked, [301])
            let holdCleared = try await store.cursor("strap_asked_block:mg")
            XCTAssertEqual(holdCleared, 0)

            await bfClean.ingest(startFrame, origin: .dataChannel)
            for f in block2Records { await bfClean.ingest(f, origin: .dataChannel) }
            let block2Ans = await bfClean.take(makeEnd(trim: 302, says: 5, unix: start + 1_950), origin: .dataChannel)
            XCTAssertNil(block2Ans?.heldBecause, "preSeed=\(preSeedBuild7Hold): Block 2 must pass cleanly")
            XCTAssertEqual(acked, [301, 302])
        }
    }

    /// Build 9 Review Blocker 2 regression:
    /// Reject `UInt32.max` (0xFFFF_FFFF) alongside `0` as invalid clock sentinels across `endUnix`,
    /// `recordTime` (both type 47 and decoded WHOOP 5 type 52 IMU), and `eventTime` for BOTH WHOOP 4 and WHOOP 5/MG.
    func testBuild9InvalidMaxClockRejectedAcrossEndUnixRecordsAndEventsForBothFamilies() async throws {
        func whoop4Record(unix: UInt32) -> [UInt8] {
            var payload = [UInt8](repeating: 0, count: 73)
            payload.replaceSubrange(4..<8, with: Self.le32(Int(unix)))
            payload[71] = 64
            return frameFromPayload(payload, type: 47, seq: 25)
        }
        func whoop5Record(unix: UInt32) throws -> [UInt8] {
            var frame = try XCTUnwrap(RawHistoryArchive.frame(hex: Self.v18))
            frame.replaceSubrange(15..<19, with: Self.le32(Int(unix)))
            frame.replaceSubrange((frame.count - 4)..., with: Self.le32(Int(crc32(Array(frame[8..<(frame.count - 4)])))))
            return frame
        }
        func makeRecord(unix: UInt32, family: DeviceFamily) throws -> [UInt8] {
            family == .whoop5 ? try whoop5Record(unix: unix) : whoop4Record(unix: unix)
        }
        func makeEvent(unix: UInt32, family: DeviceFamily) -> [UInt8] {
            family == .whoop5
                ? Self.framed([48, 1, 14, 0] + Self.le32(Int(unix)) + [0, 0, 0, 0])
                : frameFromPayload([0] + Self.le32(Int(unix)), type: 48, seq: 1, cmd: 14)
        }
        func makeStart(family: DeviceFamily) -> [UInt8] {
            family == .whoop5 ? Self.framed([49, 0, 1, 0]) : frameFromPayload([], type: 49, seq: 0, cmd: 1)
        }
        func makeEnd(trim: Int, says: Int, unix: UInt32, family: DeviceFamily) -> [UInt8] {
            family == .whoop5
                ? Self.framed([49, 0, 2] + Self.le32(Int(unix)) + [0, 0] + Self.le32(says) + Self.le32(trim) + [1, 2, 3, 4])
                : frameFromPayload(Self.le32(Int(unix)) + [0, 0] + Self.le32(says) + Self.le32(trim) + [1, 2, 3, 4], type: 49, seq: 0, cmd: 2)
        }
        func makeImu52(unix: UInt32) -> [UInt8] {
            var inner = [UInt8](repeating: 0, count: 1232)
            inner[0] = 52
            inner.replaceSubrange(7..<11, with: Self.le32(Int(unix)))
            inner[16] = 100; inner[17] = 0
            inner[622] = 100; inner[623] = 0
            let declLen = inner.count + 4
            let header: [UInt8] = [0xAA, 1, UInt8(declLen & 0xFF), UInt8((declLen >> 8) & 0xFF), 1, 0]
            let crc = crc16Modbus(header)
            return header + [UInt8(truncatingIfNeeded: crc), UInt8(crc >> 8)] + inner + Self.le32(Int(crc32(inner)))
        }

        let r = UInt32(start + 100)
        // Type-52 WHOOP 5/MG IMU recordTime checks (valid vs 0 vs UInt32.max).
        XCTAssertEqual(StrapFrameCount.recordTime(in: makeImu52(unix: r), family: .whoop5), r)
        XCTAssertNil(StrapFrameCount.recordTime(in: makeImu52(unix: 0), family: .whoop5))
        XCTAssertNil(StrapFrameCount.recordTime(in: makeImu52(unix: UInt32.max), family: .whoop5))

        for family in [DeviceFamily.whoop4, DeviceFamily.whoop5] {
            let label = family == .whoop5 ? "whoop5" : "whoop4"
            let maxRecord = try makeRecord(unix: UInt32.max, family: family)
            let zeroRecord = try makeRecord(unix: 0, family: family)
            let maxEvent = makeEvent(unix: UInt32.max, family: family)
            let zeroEvent = makeEvent(unix: 0, family: family)
            XCTAssertNil(StrapFrameCount.recordTime(in: maxRecord, family: family), "\(label): UInt32.max record clock rejected")
            XCTAssertNil(StrapFrameCount.recordTime(in: zeroRecord, family: family), "\(label): 0 record clock rejected")
            XCTAssertNil(StrapFrameCount.eventTime(in: maxEvent, family: family), "\(label): UInt32.max event clock rejected")
            XCTAssertNil(StrapFrameCount.eventTime(in: zeroEvent, family: family), "\(label): 0 event clock rejected")

            // 1. 4 valid records ending at R + unattributed (.unknown) event at R+1 + END declaring 5 with bad endUnix -> HOLDS, 0 ACKs!
            for badEndUnix in [UInt32.max, 0] {
                let store = try await WhoopStore.inMemory()
                var acks = 0
                let bf = Backfiller(store: store, deviceId: label, ackTrim: { _, _ in acks += 1 },
                                    rejectedSink: { _, _, _ in true })
                bf.begin(family: family)
                await bf.ingest(makeStart(family: family), origin: .dataChannel)
                for offset: UInt32 in 0..<4 {
                    await bf.ingest(try makeRecord(unix: r - 3 + offset, family: family), origin: .dataChannel)
                }
                await bf.ingest(makeEvent(unix: r + 1, family: family), origin: .unknown)
                let ans = await bf.take(makeEnd(trim: 401, says: 5, unix: badEndUnix, family: family), origin: .dataChannel)
                XCTAssertEqual(ans?.heldBecause, .frameMissed, "\(label): endUnix=\(badEndUnix) must NOT allow unattributed event")
                XCTAssertEqual(acks, 0)
            }

            // 2. 3 valid records ending at R + 1 record with UInt32.max clock + .unknown event at R+1 (endUnix = R+2) -> HOLDS, 0 ACKs!
            do {
                let store = try await WhoopStore.inMemory()
                var acks = 0
                let bf = Backfiller(store: store, deviceId: label, ackTrim: { _, _ in acks += 1 },
                                    rejectedSink: { _, _, _ in true })
                bf.begin(family: family)
                await bf.ingest(makeStart(family: family), origin: .dataChannel)
                for offset: UInt32 in 0..<3 {
                    await bf.ingest(try makeRecord(unix: r - 2 + offset, family: family), origin: .dataChannel)
                }
                await bf.ingest(maxRecord, origin: .dataChannel)
                await bf.ingest(makeEvent(unix: r + 1, family: family), origin: .unknown)
                let ans = await bf.take(makeEnd(trim: 402, says: 5, unix: r + 2, family: family), origin: .dataChannel)
                XCTAssertEqual(ans?.heldBecause, .frameMissed, "\(label): UInt32.max record clock must NOT admit unattributed event")
                XCTAssertEqual(acks, 0)
            }

            // 3. 4 valid records ending at R + DATA_05 event with UInt32.max clock + END declaring 5 -> HOLDS, 0 ACKs!
            do {
                let store = try await WhoopStore.inMemory()
                var acks = 0
                let bf = Backfiller(store: store, deviceId: label, ackTrim: { _, _ in acks += 1 },
                                    rejectedSink: { _, _, _ in true })
                bf.begin(family: family)
                await bf.ingest(makeStart(family: family), origin: .dataChannel)
                for offset: UInt32 in 0..<4 {
                    await bf.ingest(try makeRecord(unix: r - 3 + offset, family: family), origin: .dataChannel)
                }
                await bf.ingest(maxEvent, origin: .dataChannel)
                let ans = await bf.take(makeEnd(trim: 403, says: 5, unix: r + 600, family: family), origin: .dataChannel)
                XCTAssertEqual(ans?.heldBecause, .frameMissed, "\(label): UInt32.max DATA_05 event clock must earn 0 credit")
                XCTAssertEqual(acks, 0)
            }

            // 4. Blocker 3: 4 valid records ending at R + DATA_05 event at R+1 + END declaring 5 with sentinel
            //    endUnix (UInt32.max or 0) -> HOLDS (.frameMissed), 0 ACKs on BOTH WHOOP 4 and WHOOP 5/MG!
            for badEndUnix in [UInt32.max, 0] {
                let store = try await WhoopStore.inMemory()
                var acks = 0
                let bf = Backfiller(store: store, deviceId: label, ackTrim: { _, _ in acks += 1 },
                                    rejectedSink: { _, _, _ in true })
                bf.begin(family: family)
                await bf.ingest(makeStart(family: family), origin: .dataChannel)
                for offset: UInt32 in 0..<4 {
                    await bf.ingest(try makeRecord(unix: r - 3 + offset, family: family), origin: .dataChannel)
                }
                await bf.ingest(makeEvent(unix: r + 1, family: family), origin: .dataChannel)
                let ans = await bf.take(makeEnd(trim: 404, says: 5, unix: badEndUnix, family: family), origin: .dataChannel)
                XCTAssertEqual(ans?.heldBecause, .frameMissed, "\(label): sentinel endUnix=\(badEndUnix) must reject DATA_05 event credit")
                XCTAssertEqual(acks, 0)
            }
        }
    }

    /// Build 10 Block 56 hardware replay (`9` type-47 + `8` historical DATA_05 type-48 + `33` type-50 +
    /// `2` CRC16+CRC32-valid unfamiliar-routing type-54 wrappers, `declared = 52`) across a persisted Build-9 hold
    /// with refreshed `endUnix`, plus type `53`/`55` wrappers and strict negative controls.
    func testBuild10PuffinHistoryWrappers53_54_55AdmittedOnlyOnData05WhenWireValidAndClearsBlock56Hold() async throws {
        func framedWithRouting(_ inner: [UInt8], routing: UInt16) -> [UInt8] {
            let declLen = inner.count + 4
            let header: [UInt8] = [
                0xAA, 0x01,
                UInt8(declLen & 0xFF), UInt8((declLen >> 8) & 0xFF),
                UInt8(routing & 0xFF), UInt8((routing >> 8) & 0xFF),
            ]
            let crc16 = crc16Modbus(header)
            return header + [UInt8(crc16 & 0xFF), UInt8((crc16 >> 8) & 0xFF)] + inner + Self.le32(Int(crc32(inner)))
        }
        func makeConsole(_ index: Int, unix: Int) -> [UInt8] {
            Self.framed([50, UInt8(index & 0xFF), 2, 0] + Self.le32(unix) + [0, 0, 4, 0, 1, 0x6F, 0x6B, UInt8(index & 0xFF), 0x0A])
        }
        func makeEvent(kind: UInt8, seq: UInt8, unix: Int) -> [UInt8] {
            Self.framed([48, seq, kind, 0] + Self.le32(unix) + [0, 0, 0, 0])
        }
        func makePuffinWrapper(type: UInt8, seq: UInt8, routing: UInt16, tag: UInt8) -> [UInt8] {
            framedWithRouting([type, seq, 0x00, tag, 0x11, 0x22, 0x33, 0x44], routing: routing)
        }
        func makeEnd(trim: Int, says: Int, unix: Int, routing: UInt16 = 1) -> [UInt8] {
            framedWithRouting([49, 0, 2] + Self.le32(unix) + [0, 0] + Self.le32(says) + Self.le32(trim) + [1, 2, 3, 4],
                              routing: routing)
        }

        let startFrame = Self.framed([49, 0, 1, 0])
        let block56Records = try (0..<9).map { try record($0) }
        let block56Events = (0..<8).map { makeEvent(kind: 63, seq: UInt8($0 + 1), unix: start + $0) }
        let block56Consoles = (0..<33).map { makeConsole($0, unix: start + $0) }
        let type54A = makePuffinWrapper(type: 54, seq: 1, routing: 0x0102, tag: 0xA1)
        let type54B = makePuffinWrapper(type: 54, seq: 2, routing: 0x0405, tag: 0xB2)
        let block57Records = try (20..<25).map { try record($0) }

        // Precondition: both type-54 frames fail strict verifyFrame ONLY with invalidRouting.
        XCTAssertEqual(verifyFrame(type54A, family: .whoop5).reason, .invalidRouting)
        XCTAssertEqual(verifyFrame(type54B, family: .whoop5).reason, .invalidRouting)
        XCTAssertTrue(isWireValidPuffinHistoryWrapper(type54A, family: .whoop5))
        XCTAssertTrue(isWireValidPuffinHistoryWrapper(type54B, family: .whoop5))

        // 1. Block 56 exact hardware replay across persisted Build-9 hold (9 type-47 + 8 type-48 + 33 type-50 + 2 type-54 = 52).
        do {
            let store = try await WhoopStore.inMemory()
            var acked: [UInt32] = []
            var archived: [[UInt8]] = []

            // Seed Build-9 persisted hold: same 52-frame Block 56 where the 2 type-54 frames fail routing (.unknown simulates Build 9).
            let seedBf = Backfiller(store: store, deviceId: "mg", ackTrim: { trim, _ in acked.append(trim) },
                                    rejectedSink: { frames, _, _ in archived.append(contentsOf: frames); return true })
            seedBf.begin(family: .whoop5)
            await seedBf.ingest(startFrame, origin: .dataChannel)
            for f in block56Records + block56Events + block56Consoles { await seedBf.ingest(f, origin: .dataChannel) }
            await seedBf.ingest(type54A, origin: .unknown)
            await seedBf.ingest(type54B, origin: .unknown)
            let seedAns = await seedBf.take(makeEnd(trim: 560, says: 52, unix: start + 600), origin: .dataChannel)
            XCTAssertEqual(seedAns?.heldBecause, .frameMissed, "Build-9 hold seeds lacking=2, broken=2")
            XCTAssertEqual(seedAns?.found.leftOut.count(.failedCheck), 2)
            XCTAssertTrue(acked.isEmpty)
            let seededHold = try await store.cursor("strap_asked_block:mg")
            let seededMin = try await store.cursor("strap_asked_min:mg")
            XCTAssertNotEqual(seededHold ?? 0, 0)
            XCTAssertEqual(seededMin, 52)

            // Replay Block 56 on DATA_05 with refreshed endUnix = T2 != T1 -> clears hold, archives wrappers, emits 1 ACK, Block 57 passes!
            archived.removeAll()
            let bf = Backfiller(store: store, deviceId: "mg", ackTrim: { trim, _ in acked.append(trim) },
                                rejectedSink: { frames, _, _ in archived.append(contentsOf: frames); return true })
            bf.begin(family: .whoop5)
            await bf.ingest(startFrame, origin: .dataChannel)
            for f in block56Records + block56Events + block56Consoles + [type54A, type54B] {
                await bf.ingest(f, origin: .dataChannel)
            }
            let block56Ans = await bf.take(makeEnd(trim: 560, says: 52, unix: start + 720), origin: .dataChannel)
            XCTAssertNil(block56Ans?.heldBecause, "DATA_05 wire-valid type-54 wrappers must clear Block 56 persisted hold")
            XCTAssertEqual(block56Ans?.found.frames, 52)
            XCTAssertEqual(block56Ans?.found.leftOut.count(.failedCheck), 0)
            XCTAssertEqual(block56Ans?.found.leftOut.count(.unknownType), 2)
            XCTAssertTrue(archived.contains(type54A), "type54A raw bytes archived before ACK")
            XCTAssertTrue(archived.contains(type54B), "type54B raw bytes archived before ACK")
            XCTAssertEqual(acked, [560])
            let clearedHold = try await store.cursor("strap_asked_block:mg")
            let trimCursor = try await store.cursor(WhoopStore.strapTrimCursor)
            XCTAssertEqual(clearedHold, 0)
            XCTAssertEqual(trimCursor, 560)

            // Block 57 passes cleanly.
            await bf.ingest(startFrame, origin: .dataChannel)
            for f in block57Records { await bf.ingest(f, origin: .dataChannel) }
            let block57Ans = await bf.take(makeEnd(trim: 561, says: 5, unix: start + 780), origin: .dataChannel)
            XCTAssertNil(block57Ans?.heldBecause, "Block 57 must pass after Block 56 hold clears")
            XCTAssertEqual(acked, [560, 561])
        }

        // 2. Type 53 (RELATIVE_PUFFIN_EVENTS) and Type 55 (RELATIVE_BATTERY_PACK_CONSOLE_LOGS) on DATA_05 pass when CRC-valid.
        do {
            let store = try await WhoopStore.inMemory()
            var acked: [UInt32] = []
            var archived: [[UInt8]] = []
            let bf = Backfiller(store: store, deviceId: "mg", ackTrim: { trim, _ in acked.append(trim) },
                                rejectedSink: { frames, _, _ in archived.append(contentsOf: frames); return true })
            let type53 = makePuffinWrapper(type: 53, seq: 3, routing: 0x0203, tag: 0x53)
            let type55 = makePuffinWrapper(type: 55, seq: 4, routing: 0x0506, tag: 0x55)
            bf.begin(family: .whoop5)
            await bf.ingest(startFrame, origin: .dataChannel)
            for f in try (0..<3).map({ try record($0) }) + [type53, type55] {
                await bf.ingest(f, origin: .dataChannel)
            }
            let ans = await bf.take(makeEnd(trim: 562, says: 5, unix: start + 800), origin: .dataChannel)
            XCTAssertNil(ans?.heldBecause, "DATA_05 wire-valid type 53 and 55 wrappers must pass cleanly")
            XCTAssertEqual(ans?.found.leftOut.count(.failedCheck), 0)
            XCTAssertEqual(ans?.found.leftOut.count(.unknownType), 2)
            XCTAssertTrue(archived.contains(type53))
            XCTAssertTrue(archived.contains(type55))
            XCTAssertEqual(acked, [562])
        }

        // 3. Negative controls: bad CRC-32 / bad CRC-16 on type 54 -> MUST hold (0 ACKs).
        for corruptHeader in [false, true] {
            let store = try await WhoopStore.inMemory()
            var acks = 0
            let bf = Backfiller(store: store, deviceId: "mg", ackTrim: { _, _ in acks += 1 },
                                rejectedSink: { _, _, _ in true })
            var bad54 = type54A
            if corruptHeader { bad54[6] ^= 0xFF } else { bad54[bad54.count - 1] ^= 0xFF }
            bf.begin(family: .whoop5)
            await bf.ingest(startFrame, origin: .dataChannel)
            for f in try (0..<4).map({ try record($0) }) { await bf.ingest(f, origin: .dataChannel) }
            await bf.ingest(bad54, origin: .dataChannel)
            let ans = await bf.take(makeEnd(trim: 563, says: 5, unix: start + 820), origin: .dataChannel)
            XCTAssertNotNil(ans?.heldBecause, "corruptHeader=\(corruptHeader): CRC-corrupt type-54 must hold")
            XCTAssertEqual(ans?.found.leftOut.count(.failedCheck), 1)
            XCTAssertEqual(acks, 0)
        }

        // 4. Negative controls: unfamiliar-routing type 54 on UNKNOWN or EVENT_04 -> MUST hold (0 ACKs).
        for badOrigin in [StrapFrameOrigin.unknown, .eventChannel, .commandChannel, .auxChannel] {
            let store = try await WhoopStore.inMemory()
            var acks = 0
            let bf = Backfiller(store: store, deviceId: "mg", ackTrim: { _, _ in acks += 1 },
                                rejectedSink: { _, _, _ in true })
            bf.begin(family: .whoop5)
            await bf.ingest(startFrame, origin: .dataChannel)
            for f in try (0..<4).map({ try record($0) }) { await bf.ingest(f, origin: .dataChannel) }
            await bf.ingest(type54A, origin: badOrigin)
            let ans = await bf.take(makeEnd(trim: 564, says: 5, unix: start + 840), origin: .dataChannel)
            XCTAssertNotNil(ans?.heldBecause, "origin=\(badOrigin): non-DATA_05 unfamiliar-routing type-54 must hold")
            XCTAssertEqual(ans?.found.leftOut.count(.failedCheck), 1)
            XCTAssertEqual(acks, 0)
        }

        // 5. Negative controls: unfamiliar-routing METADATA (type 49 AND MG alias 56) and command response (36) on DATA_05 -> MUST be rejected (0 ACKs).
        do {
            let store = try await WhoopStore.inMemory()
            var acks = 0
            let bf = Backfiller(store: store, deviceId: "mg", ackTrim: { _, _ in acks += 1 },
                                rejectedSink: { _, _, _ in true })
            bf.begin(family: .whoop5)
            await bf.ingest(startFrame, origin: .dataChannel)
            for f in try (0..<5).map({ try record($0) }) { await bf.ingest(f, origin: .dataChannel) }
            let badRoutingEnd49 = makeEnd(trim: 565, says: 5, unix: start + 860, routing: 0x0102)
            let end49Ans = await bf.take(badRoutingEnd49, origin: .dataChannel)
            XCTAssertNil(end49Ans, "unfamiliar-routing type-49 HISTORY_END must not be accepted as a valid END")
            let badRoutingEnd56 = framedWithRouting([56, 0, 2] + Self.le32(start + 860) + [0, 0] + Self.le32(5) + Self.le32(565) + [1, 2, 3, 4],
                                                    routing: 0x0102)
            let end56Ans = await bf.take(badRoutingEnd56, origin: .dataChannel)
            XCTAssertNil(end56Ans, "unfamiliar-routing type-56 PUFFIN_METADATA HISTORY_END must not be accepted as a valid END")
            XCTAssertEqual(acks, 0)

            let storeCmd = try await WhoopStore.inMemory()
            let bfCmd = Backfiller(store: storeCmd, deviceId: "mg", ackTrim: { _, _ in acks += 1 },
                                   rejectedSink: { _, _, _ in true })
            let badRoutingCmd36 = framedWithRouting([36, 1, 34, 1, 0, 0, 0, 0], routing: 0x0102)
            XCTAssertEqual(verifyFrame(badRoutingCmd36, family: .whoop5).reason, .invalidRouting)
            bfCmd.begin(family: .whoop5)
            await bfCmd.ingest(startFrame, origin: .dataChannel)
            for f in try (0..<4).map({ try record($0) }) { await bfCmd.ingest(f, origin: .dataChannel) }
            await bfCmd.ingest(badRoutingCmd36, origin: .dataChannel)
            let cmdAns = await bfCmd.take(makeEnd(trim: 566, says: 5, unix: start + 880), origin: .dataChannel)
            XCTAssertNotNil(cmdAns?.heldBecause, "unfamiliar-routing control type-36 must still be rejected")
            XCTAssertEqual(cmdAns?.found.leftOut.count(.failedCheck), 1)
            XCTAssertEqual(acks, 0)
        }

        // 6. Blocker 1: Block 56 closed by strict-routing WHOOP 5 type-56 HISTORY_END + type-56 HISTORY_COMPLETE
        //    passes cleanly with 1 ACK and `.complete`, while unfamiliar-routing type 56 is rejected (0 ACKs).
        do {
            let store = try await WhoopStore.inMemory()
            var acked: [UInt32] = []
            let bf = Backfiller(store: store, deviceId: "mg", ackTrim: { trim, _ in acked.append(trim) },
                                rejectedSink: { _, _, _ in true })
            let end56 = framedWithRouting([56, 0, 2] + Self.le32(start + 900) + [0, 0] + Self.le32(52) + Self.le32(567) + [1, 2, 3, 4],
                                          routing: 0x0001)
            let complete56 = framedWithRouting([56, 0, 3, 0], routing: 0x0001)
            bf.begin(family: .whoop5)
            await bf.ingest(startFrame, origin: .dataChannel)
            for f in block56Records + block56Events + block56Consoles + [type54A, type54B] {
                await bf.ingest(f, origin: .dataChannel)
            }
            let ans56 = await bf.take(end56, origin: .dataChannel)
            XCTAssertNil(ans56?.heldBecause, "strict-routing WHOOP 5 type-56 HISTORY_END must pass Block 56 cleanly")
            XCTAssertEqual(acked, [567])
            XCTAssertEqual(HistoryStep(parseFrame(complete56, family: .whoop5), family: .whoop5), .complete)
            let compAns = await bf.take(complete56, origin: .dataChannel)
            XCTAssertNil(compAns)
        }
    }

    /// Build 10 V2 unified fixes in `StrapFrameCount` & `Backfiller`:
    ///  1. General unfamiliar-routing WHOOP 5/MG Format 1 body frames (unknown type `60`) on `DATA_05` pass & archive.
    ///  2. Off-wrist charging `DATA_05` blocks: recordless (`0` type-47) event+console block, `+120s` & `+5000s`
    ///     `DATA_05` charging events, and stray-byte `.inTheBlock` inside a complete event-bearing `DATA_05` block ALL PASS.
    ///  3. Persisted hold recovery: recordless same-token persisted hold clears on complete `DATA_05` replay;
    ///     wrap-safe `ExternalTrimRange` clears obsolete persisted hold on genuine external trim, while
    ///     unverified disjoint later END, held-inside-backlog, and wrap counterexample STILL HOLD!
    func testBuild10V2GeneralBodyFramesOffWristChargingEventsAndPersistedHoldRecovery() async throws {
        func framedWithRouting(_ inner: [UInt8], routing: UInt16) -> [UInt8] {
            let declLen = inner.count + 4
            let header: [UInt8] = [
                0xAA, 0x01,
                UInt8(declLen & 0xFF), UInt8((declLen >> 8) & 0xFF),
                UInt8(routing & 0xFF), UInt8((routing >> 8) & 0xFF),
            ]
            let crc16 = crc16Modbus(header)
            return header + [UInt8(crc16 & 0xFF), UInt8((crc16 >> 8) & 0xFF)] + inner + Self.le32(Int(crc32(inner)))
        }
        func makeConsole(_ index: Int, unix: Int) -> [UInt8] {
            Self.framed([50, UInt8(index & 0xFF), 2, 0] + Self.le32(unix) + [0, 0, 4, 0, 1, 0x6F, 0x6B, UInt8(index & 0xFF), 0x0A])
        }
        func makeEvent(kind: UInt8, seq: UInt8, unix: Int) -> [UInt8] {
            Self.framed([48, seq, kind, 0] + Self.le32(unix) + [0, 0, 0, 0])
        }
        func makeEnd(trim: Int, says: Int, unix: Int) -> [UInt8] {
            Self.framed([49, 0, 2] + Self.le32(unix) + [0, 0] + Self.le32(says) + Self.le32(trim) + [1, 2, 3, 4])
        }
        let startFrame = Self.framed([49, 0, 1, 0])

        // 1. Unknown Format 1 body frame (type 60) with unfamiliar routing on DATA_05 passes & archives verbatim.
        do {
            let store = try await WhoopStore.inMemory()
            var acked: [UInt32] = []
            var archived: [[UInt8]] = []
            let bf = Backfiller(store: store, deviceId: "mg", ackTrim: { trim, _ in acked.append(trim) },
                                rejectedSink: { frames, _, _ in archived.append(contentsOf: frames); return true })
            let type60 = framedWithRouting([60, 7, 0, 0x42, 0xDE, 0xAD, 0xBE, 0xEF], routing: 0x0708)
            XCTAssertTrue(isWireValidWhoop5HistoryBodyFrame(type60, family: .whoop5))
            bf.begin(family: .whoop5)
            await bf.ingest(startFrame, origin: .dataChannel)
            for s in 0..<4 { await bf.ingest(try record(s), origin: .dataChannel) }
            await bf.ingest(type60, origin: .dataChannel)
            let ans = await bf.take(makeEnd(trim: 601, says: 5, unix: start + 100), origin: .dataChannel)
            XCTAssertNil(ans?.heldBecause, "unknown Format 1 body type 60 on DATA_05 must pass")
            XCTAssertEqual(ans?.found.leftOut.count(.failedCheck), 0)
            XCTAssertEqual(ans?.found.leftOut.count(.unknownType), 1)
            XCTAssertTrue(archived.contains(type60))
            XCTAssertEqual(acked, [601])
        }

        // 2. Off-wrist charging DATA_05 blocks: recordless (0 type-47) event+console, +120s/+5000s events,
        // and complete event-bearing block with stray byte (.inTheBlock) ALL PASS.
        do {
            let store = try await WhoopStore.inMemory()
            var acked: [UInt32] = []
            let bf = Backfiller(store: store, deviceId: "mg", ackTrim: { trim, _ in acked.append(trim) })
            bf.begin(family: .whoop5)

            // Recordless (0 type-47): 3 charging events + 2 console frames = 5 declared.
            await bf.ingest(startFrame, origin: .dataChannel)
            await bf.ingest(makeEvent(kind: 10, seq: 1, unix: start + 100), origin: .dataChannel) // WRIST_OFF
            await bf.ingest(makeEvent(kind: 7, seq: 2, unix: start + 220), origin: .dataChannel)  // CHARGING_ON (+120s)
            await bf.ingest(makeEvent(kind: 21, seq: 3, unix: start + 5200), origin: .dataChannel) // BATTERY_PACK_CONNECTED (+5000s)
            await bf.ingest(makeConsole(1, unix: start + 225), origin: .dataChannel)
            await bf.ingest(makeConsole(2, unix: start + 5205), origin: .dataChannel)
            let recordlessAns = await bf.take(makeEnd(trim: 610, says: 5, unix: start + 5210), origin: .dataChannel)
            XCTAssertNil(recordlessAns?.heldBecause, "recordless DATA_05 charging block must pass")

            // Off-wrist +120s and +5000s DATA_05 events beside 3 records + stray byte in block -> PASSES!
            await bf.ingest(startFrame, origin: .dataChannel)
            for s in 0..<3 { await bf.ingest(try record(s), origin: .dataChannel) }
            await bf.ingest([], origin: .dataChannel) // stray byte inside block with verified complete count
            await bf.ingest(makeEvent(kind: 7, seq: 4, unix: start + 122), origin: .dataChannel)
            await bf.ingest(makeEvent(kind: 8, seq: 5, unix: start + 5002), origin: .dataChannel)
            let gapAns = await bf.take(makeEnd(trim: 611, says: 5, unix: start + 5010), origin: .dataChannel)
            XCTAssertNil(gapAns?.heldBecause, "+120s/+5000s DATA_05 charging events with complete count and in-block stray must pass")
            XCTAssertEqual(acked, [610, 611])
        }

        // 3a. Persisted recordless (0 type-47) hold clears cleanly on complete same-token DATA_05 replay.
        do {
            let store = try await WhoopStore.inMemory()
            var acked: [UInt32] = []
            let ev1 = makeEvent(kind: 10, seq: 1, unix: start + 10)
            let ev2 = makeEvent(kind: 7, seq: 2, unix: start + 20)
            let ev3 = makeEvent(kind: 21, seq: 3, unix: start + 30)

            let bfHold = Backfiller(store: store, deviceId: "mg", ackTrim: { trim, _ in acked.append(trim) })
            bfHold.begin(family: .whoop5)
            await bfHold.ingest(startFrame, origin: .dataChannel)
            await bfHold.ingest(ev1, origin: .dataChannel)
            await bfHold.ingest(ev2, origin: .dataChannel)
            let holdAns = await bfHold.take(makeEnd(trim: 620, says: 3, unix: start + 40), origin: .dataChannel)
            XCTAssertEqual(holdAns?.heldBecause, .frameMissed)
            XCTAssertTrue(acked.isEmpty)

            let bfReplay = Backfiller(store: store, deviceId: "mg", ackTrim: { trim, _ in acked.append(trim) })
            bfReplay.begin(family: .whoop5)
            await bfReplay.ingest(startFrame, origin: .dataChannel)
            await bfReplay.ingest(ev1, origin: .dataChannel)
            await bfReplay.ingest(ev2, origin: .dataChannel)
            await bfReplay.ingest(ev3, origin: .dataChannel)
            let replayAns = await bfReplay.take(makeEnd(trim: 620, says: 3, unix: start + 90), origin: .dataChannel)
            XCTAssertNil(replayAns?.heldBecause, "recordless persisted hold must clear on complete same-token DATA_05 replay")
            XCTAssertEqual(acked, [620])
            let cleared = try await store.cursor("strap_asked_block:mg")
            XCTAssertEqual(cleared, 0)
        }

        // 3b. Blocker 5: Persisted hold clears ONLY when wrap-safe `ExternalTrimRange` proves held trim sits
        // strictly outside `[readPointer, writePointer)` and incoming trim sits inside it; unverified disjoint
        // later END, held-inside-backlog, and Codex's wrap counterexample (cap=1024, read=1000, write=20, held=4, END=8)
        // MUST ALL STILL HOLD!
        do {
            let store = try await WhoopStore.inMemory()
            var acked: [UInt32] = []
            var logs: [String] = []

            let bfHold = Backfiller(store: store, deviceId: "mg", ackTrim: { trim, _ in acked.append(trim) })
            bfHold.begin(family: .whoop5)
            await bfHold.ingest(startFrame, origin: .dataChannel)
            for s in 0..<4 { await bfHold.ingest(try record(s), origin: .dataChannel) }
            let holdAns = await bfHold.take(makeEnd(trim: 630, says: 5, unix: start + 100), origin: .dataChannel)
            XCTAssertEqual(holdAns?.heldBecause, .frameMissed)

            // Disjoint later block 640 WITHOUT externalRange -> MUST STILL HOLD (R1 Step 4) with stopSync == true.
            let bfNoRange = Backfiller(store: store, deviceId: "mg", ackTrim: { trim, _ in acked.append(trim) })
            bfNoRange.begin(family: .whoop5)
            await bfNoRange.ingest(startFrame, origin: .dataChannel)
            for s in 20..<25 { await bfNoRange.ingest(try record(s), origin: .dataChannel) }
            let noRangeAns = await bfNoRange.take(makeEnd(trim: 640, says: 5, unix: start + 200), origin: .dataChannel)
            XCTAssertEqual(noRangeAns?.heldBecause, .frameMissed, "unverified disjoint later END must still hold")
            XCTAssertEqual(noRangeAns?.stopSync, true)
            XCTAssertTrue(acked.isEmpty)

            // Disjoint later block 640 WITH read=630, write=700, cap=1024 (held 630 is INSIDE [630, 700)) -> MUST STILL HOLD.
            let bfEqualRange = Backfiller(store: store, deviceId: "mg", ackTrim: { trim, _ in acked.append(trim) })
            bfEqualRange.rangeReadUnix = start + 200
            bfEqualRange.externalRange = ExternalTrimRange(readPointer: 630, writePointer: 700, capacity: 1024)
            bfEqualRange.begin(family: .whoop5)
            await bfEqualRange.ingest(startFrame, origin: .dataChannel)
            for s in 20..<25 { await bfEqualRange.ingest(try record(s), origin: .dataChannel) }
            let equalRangeAns = await bfEqualRange.take(makeEnd(trim: 640, says: 5, unix: start + 210), origin: .dataChannel)
            XCTAssertEqual(equalRangeAns?.heldBecause, .frameMissed, "held trim inside active backlog must still hold")
            XCTAssertTrue(acked.isEmpty)

            // Genuine external trim: cap=1024, read=635, write=700, held=630, END=640 -> CLEARS obsolete hold & logs gap!
            let bfExtTrim = Backfiller(store: store, deviceId: "mg", ackTrim: { trim, _ in acked.append(trim) },
                                       log: { logs.append($0) })
            bfExtTrim.rangeReadUnix = start + 220
            bfExtTrim.externalRange = ExternalTrimRange(readPointer: 635, writePointer: 700, capacity: 1024)
            bfExtTrim.begin(family: .whoop5)
            await bfExtTrim.ingest(startFrame, origin: .dataChannel)
            for s in 20..<25 { await bfExtTrim.ingest(try record(s), origin: .dataChannel) }
            let extTrimAns = await bfExtTrim.take(makeEnd(trim: 640, says: 5, unix: start + 220), origin: .dataChannel)
            XCTAssertNil(extTrimAns?.heldBecause, "genuine external trim outside [635, 700) must clear obsolete hold")
            XCTAssertEqual(acked, [640])
            XCTAssertTrue(logs.contains { $0.contains("obsolete") && $0.contains("history gap") })
            let cleared = try await store.cursor("strap_asked_block:mg")
            XCTAssertEqual(cleared, 0)
        }

        // 3c. Blocker 5 wrap counterexample: cap=1024, read=1000, write=20, held=4, incoming END=8.
        //     Active backlog [1000, 20) wraps across 0 and STILL contains held=4 -> MUST HOLD (0 ACKs)!
        do {
            let store = try await WhoopStore.inMemory()
            var acked: [UInt32] = []
            let bfWrapHold = Backfiller(store: store, deviceId: "mg", ackTrim: { trim, _ in acked.append(trim) })
            bfWrapHold.begin(family: .whoop5)
            await bfWrapHold.ingest(startFrame, origin: .dataChannel)
            for s in 0..<4 { await bfWrapHold.ingest(try record(s), origin: .dataChannel) }
            let holdAns = await bfWrapHold.take(makeEnd(trim: 4, says: 5, unix: start + 100), origin: .dataChannel)
            XCTAssertEqual(holdAns?.heldBecause, .frameMissed)

            let bfWrap = Backfiller(store: store, deviceId: "mg", ackTrim: { trim, _ in acked.append(trim) })
            bfWrap.rangeReadUnix = start + 200
            bfWrap.externalRange = ExternalTrimRange(readPointer: 1000, writePointer: 20, capacity: 1024)
            bfWrap.begin(family: .whoop5)
            await bfWrap.ingest(startFrame, origin: .dataChannel)
            for s in 20..<25 { await bfWrap.ingest(try record(s), origin: .dataChannel) }
            let wrapAns = await bfWrap.take(makeEnd(trim: 8, says: 5, unix: start + 200), origin: .dataChannel)
            XCTAssertEqual(wrapAns?.heldBecause, .frameMissed, "wrap counterexample (read=1000, write=20, cap=1024, held=4, END=8) MUST HOLD")
            XCTAssertEqual(wrapAns?.stopSync, true)
            XCTAssertTrue(acked.isEmpty)
        }
    }

    // MARK: - Build 12: Covered Clock-Changed Empty END Hold Recovery

    private static func le16(_ value: UInt16) -> [UInt8] {
        [UInt8(value & 0xFF), UInt8((value >> 8) & 0xFF)]
    }

    /// Verified 36-byte padded WHOOP 5/MG `HISTORY_END` (type 49, subtype 2, 3 zero pad bytes) matching hardware `50.38.1.0`.
    private static func paddedWhoop5End(
        trim: UInt32,
        secondWord: [UInt8] = [0x10, 0x00, 0x00, 0x00],
        says: Int,
        unix: UInt32,
        subsec: UInt16 = 0x370A,
        seq: UInt8 = 0x6A,
        trailingPad: [UInt8] = [0, 0, 0]
    ) -> [UInt8] {
        let inner: [UInt8] = [49, seq, 2]
            + le32(Int(truncatingIfNeeded: unix))
            + le16(subsec)
            + le32(says)
            + le32(Int(truncatingIfNeeded: trim))
            + secondWord
            + trailingPad
        return framed(inner)
    }

    private static func whoop5Event(kind: UInt8, seq: UInt8, unix: Int) -> [UInt8] {
        framed([48, seq, kind, 0] + le32(unix) + [0, 0, 0, 0])
    }

    private static func whoop4Record(unix: Int) -> [UInt8] {
        var payload = [UInt8](repeating: 0, count: 73)
        payload.replaceSubrange(4..<8, with: le32(unix))
        payload[71] = 64
        return frameFromPayload(payload, type: 47, seq: 25)
    }

    private static func whoop4End(trim: UInt32, says: Int, unix: UInt32, subsec: UInt16 = 0, seq: UInt8 = 0) -> [UInt8] {
        let payload = le32(Int(truncatingIfNeeded: unix)) + le16(subsec) + le32(says)
            + le32(Int(truncatingIfNeeded: trim)) + [1, 2, 3, 4]
        return frameFromPayload(payload, type: 49, seq: seq, cmd: 2)
    }

    /// Build 12 shared fixture: owned MG sync with persistent SQLite store + RawHistoryArchives.
    /// 60/60 submitted (token A) -> immediate clock-changed empty END A (seconds-only, subsecond-only,
    /// and full incident replay with extra empty A + stored B rows + repeated empty Bs) -> hold persisted
    /// fail-closed with `stopSync == true` -> reopen store -> fresh correlated range at A -> 62/62 B
    /// (60 type-47 + DATA_05 type-48 kinds 29 and 110 at zero-based positions 30/31) at +4 clears candidate
    /// hold, emits exact ACK B (no second ACK A), drains block C + HISTORY_COMPLETE cleanly.
    func testCoveredClockOnlyEndCannotPoisonVerifiedSuccessorAfterReopen() async throws {
        let startFrame = Self.framed([49, 0, 1, 0])
        let completeFrame = Self.framed([49, 0, 3, 0])
        let trimA: UInt32 = 1014
        let trimB: UInt32 = 1018
        let trimC: UInt32 = 1022
        let secondWordA: [UInt8] = [0x10, 0x00, 0x00, 0x00]
        let tokenA = Self.le32(Int(trimA)) + secondWordA
        let tokenB = Self.le32(Int(trimB)) + secondWordA
        let tokenC = Self.le32(Int(trimC)) + secondWordA
        let baseEndUnix = UInt32(start + 600)

        func makeBlockBFrames(offset: Int) throws -> [[UInt8]] {
            var frames: [[UInt8]] = []
            for idx in 0..<60 {
                if idx == 30 {
                    frames.append(Self.whoop5Event(kind: 29, seq: 30, unix: start + offset + 30))
                    frames.append(Self.whoop5Event(kind: 110, seq: 31, unix: start + offset + 31))
                }
                frames.append(try record(offset + idx))
            }
            return frames
        }

        // 1. Primary shared fixture (seconds-only change + store reopen + block C + HISTORY_COMPLETE).
        for variant in ["secondsOnly", "subsecondOnly", "incidentReplay"] {
            let dir = FileManager.default.temporaryDirectory
                .appendingPathComponent("b12-covered-\(variant)-\(UUID().uuidString)", isDirectory: true)
            try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
            defer { try? FileManager.default.removeItem(at: dir) }
            let dbPath = dir.appendingPathComponent("whoop.sqlite").path
            let archives = RawHistoryArchives(root: dir.appendingPathComponent("archives", isDirectory: true))

            let recordsA = try (0..<60).map { try record($0) }
            let framesB = try makeBlockBFrames(offset: 100)
            let recordsC = try (200..<205).map { try record($0) }
            let endA = Self.paddedWhoop5End(trim: trimA, secondWord: secondWordA, says: 60, unix: baseEndUnix, subsec: 0x1000, seq: 1)
            let endAClockChanged: [UInt8] = variant == "subsecondOnly"
                ? Self.paddedWhoop5End(trim: trimA, secondWord: secondWordA, says: 60, unix: baseEndUnix, subsec: 0x1001, seq: 2)
                : Self.paddedWhoop5End(trim: trimA, secondWord: secondWordA, says: 60, unix: baseEndUnix + 1, subsec: 0x1000, seq: 2)
            let endB = Self.paddedWhoop5End(trim: trimB, secondWord: secondWordA, says: 62, unix: baseEndUnix + 120, subsec: 0x2000, seq: 10)
            let endC = Self.paddedWhoop5End(trim: trimC, secondWord: secondWordA, says: 5, unix: baseEndUnix + 180, subsec: 0x2100, seq: 11)

            // Attempt 1: 60/60 submitted -> immediate clock-changed empty END A -> fail-closed candidate hold.
            let store1 = try await WhoopStore(path: dbPath)
            var emittedAttempt1: [[UInt8]] = []
            let attempt1Id = UUID()
            let bf1 = Backfiller(
                store: store1,
                deviceId: "mg",
                ackTrim: { _, endData in
                    emittedAttempt1.append(endData)
                },
                enableRawCapture: true,
                archives: archives
            )
            bf1.begin(family: .whoop5, linkGeneration: 1, attempt: attempt1Id)
            bf1.recordFreshExternalRange(ExternalTrimRange(readPointer: 1000, writePointer: 1090, capacity: 131_072))
            await bf1.ingest(startFrame, origin: .dataChannel)
            for f in recordsA { await bf1.ingest(f, origin: .dataChannel) }
            let ansA = await bf1.take(endA, origin: .dataChannel)
            XCTAssertNil(ansA?.heldBecause, variant)
            XCTAssertEqual(ansA?.endData, tokenA.hexLower, variant)
            XCTAssertEqual(emittedAttempt1, [tokenA], variant)
            let scopeA = try XCTUnwrap(bf1.pendingHostAckSubmissionScope, variant)
            let confirmedA = bf1.confirmHostAckSubmitted(
                source: scopeA.source,
                generation: scopeA.generation,
                attempt: scopeA.attempt,
                sequence: scopeA.sequence,
                revision: scopeA.revision,
                digest: scopeA.digest,
                end: tokenA,
                rawDurable: bf1.lastAckChunkRawDurable
            )
            XCTAssertTrue(confirmedA, "\(variant): host ACK submission confirmation must succeed")

            let revKey = HistoryBlockReceipt.revisionKey(for: "mg")
            let revAfterA = try await store1.cursor(revKey)
            let trimAfterA = try await store1.cursor(WhoopStore.strapTrimCursor)
            XCTAssertEqual(revAfterA, 1, variant)
            XCTAssertEqual(trimAfterA, Int(trimA), variant)

            // Immediate clock-changed empty END A (no body, no START) -> fail-closed frameMissed + stopSync == true.
            let ansEmptyA = await bf1.take(endAClockChanged, origin: .dataChannel)
            XCTAssertEqual(ansEmptyA?.heldBecause, .frameMissed, variant)
            XCTAssertEqual(ansEmptyA?.stopSync, true, variant)
            XCTAssertNil(ansEmptyA?.endData, variant)
            XCTAssertFalse(bf1.isBackfilling, variant)
            XCTAssertEqual(emittedAttempt1, [tokenA], "\(variant): zero extra ACK on clock-changed empty END")
            let revAfterEmptyA = try await store1.cursor(revKey)
            let trimAfterEmptyA = try await store1.cursor(WhoopStore.strapTrimCursor)
            XCTAssertEqual(revAfterEmptyA, revAfterA, "\(variant): no new receipt on held empty END")
            XCTAssertEqual(trimAfterEmptyA, Int(trimA), "\(variant): no new cursor on held empty END")
            let diag = try XCTUnwrap(ansEmptyA?.adjacentEndDiag, variant)
            XCTAssertTrue(diag.fullTokenEqual, variant)
            XCTAssertEqual(diag.secondsEqual, variant == "subsecondOnly", variant)
            XCTAssertEqual(diag.subsecondEqual, variant != "subsecondOnly", variant)
            XCTAssertTrue(diag.declarationEqual, variant)
            XCTAssertFalse(diag.startSinceAccepted, variant)
            XCTAssertFalse(diag.bodySinceAccepted, variant)
            XCTAssertFalse(diag.lossSinceAccepted, variant)
            XCTAssertTrue(diag.receiptMatched, variant)
            XCTAssertTrue(diag.hostSubmitted, variant)

            if variant == "incidentReplay" {
                // Block 28.6: extra empty A -> earlierBlockHeld.
                let ansExtraEmptyA = await bf1.take(
                    Self.paddedWhoop5End(trim: trimA, secondWord: secondWordA, says: 60, unix: baseEndUnix + 2, subsec: 0x1000, seq: 3),
                    origin: .dataChannel
                )
                XCTAssertEqual(ansExtraEmptyA?.heldBecause, .earlierBlockHeld)

                // Block 28.7: full 62/62 B arrives in the same attempt -> rows stored into SQLite, held earlierBlockHeld.
                await bf1.ingest(startFrame, origin: .dataChannel)
                for f in framesB { await bf1.ingest(f, origin: .dataChannel) }
                let ansSameAttemptB = await bf1.take(endB, origin: .dataChannel)
                XCTAssertEqual(ansSameAttemptB?.heldBecause, .earlierBlockHeld)
                XCTAssertNil(ansSameAttemptB?.endData)

                // Blocks 28.8-28.11: repeated empty Bs -> earlierBlockHeld each.
                for r in 1...4 {
                    let emptyB = await bf1.take(
                        Self.paddedWhoop5End(trim: trimB, secondWord: secondWordA, says: 62, unix: baseEndUnix + UInt32(120 + r * 2), subsec: 0x2000, seq: UInt8(10 + r)),
                        origin: .dataChannel
                    )
                    XCTAssertEqual(emptyB?.heldBecause, .earlierBlockHeld)
                }
            } else {
                // Later block in the same attempt must remain held as earlierBlockHeld.
                await bf1.ingest(startFrame, origin: .dataChannel)
                for f in framesB { await bf1.ingest(f, origin: .dataChannel) }
                let sameAttemptB = await bf1.take(endB, origin: .dataChannel)
                XCTAssertEqual(sameAttemptB?.heldBecause, .earlierBlockHeld, variant)
                XCTAssertNil(sameAttemptB?.endData, variant)
            }
            XCTAssertEqual(emittedAttempt1, [tokenA], variant)
            let holdBeforeReopen = try await store1.cursor("strap_asked_block:mg")
            let candBeforeReopen = try await store1.historyStateString(forKey: "strap_asked_covered_candidate.v1:mg")
            XCTAssertNotEqual(holdBeforeReopen ?? 0, 0, variant)
            XCTAssertNotNil(candBeforeReopen, variant)
            bf1.timeoutFired()
            bf1.linkEnded()
            try store1.close()

            // Reopen the exact same SQLite store on disk!
            let store2 = try await WhoopStore(path: dbPath)
            defer { try? store2.close() }

            // In incidentReplay, verify deduplicated B rows do NOT excuse a missing frame (61/62 must still hold!).
            if variant == "incidentReplay" {
                var emittedShort: [[UInt8]] = []
                let bfShort = Backfiller(store: store2, deviceId: "mg", ackTrim: { _, endData in emittedShort.append(endData) },
                                         enableRawCapture: true, archives: archives)
                bfShort.begin(family: .whoop5, linkGeneration: 2, attempt: UUID())
                bfShort.recordFreshExternalRange(ExternalTrimRange(readPointer: trimA, writePointer: trimA + 87, capacity: 131_072))
                await bfShort.ingest(startFrame, origin: .dataChannel)
                for f in framesB.dropLast() { await bfShort.ingest(f, origin: .dataChannel) }
                let shortB = await bfShort.take(endB, origin: .dataChannel)
                XCTAssertEqual(shortB?.heldBecause, .frameMissed, "deduplicated rows must never excuse a missing frame")
                XCTAssertTrue(emittedShort.isEmpty)
                bfShort.linkEnded()
            }

            // Fresh sync (new generation & attempt) with fresh correlated GET_DATA_RANGE at A -> 62/62 B clears hold!
            var emittedAttempt2: [[UInt8]] = []
            let bf2 = Backfiller(store: store2, deviceId: "mg", ackTrim: { _, endData in emittedAttempt2.append(endData) },
                                 enableRawCapture: true, archives: archives)
            let hasCand = await bf2.hasCoveredCandidateHold()
            XCTAssertTrue(hasCand, variant)
            bf2.begin(family: .whoop5, linkGeneration: 3, attempt: UUID())
            bf2.recordFreshExternalRange(ExternalTrimRange(readPointer: trimA, writePointer: trimA + 87, capacity: 131_072))
            await bf2.ingest(startFrame, origin: .dataChannel)
            for f in framesB { await bf2.ingest(f, origin: .dataChannel) }
            let ansB = await bf2.take(endB, origin: .dataChannel)
            XCTAssertNil(ansB?.heldBecause, "\(variant): verified 62/62 successor B must clear covered candidate hold")
            XCTAssertEqual(ansB?.endData, tokenB.hexLower, variant)
            XCTAssertEqual(ansB?.adjacentEndDiag?.rangeEligible, true, variant)
            XCTAssertEqual(ansB?.adjacentEndDiag?.receiptMatched, true, variant)
            XCTAssertEqual(ansB?.adjacentEndDiag?.hostSubmitted, true, variant)
            let clearedHold = try await store2.cursor("strap_asked_block:mg")
            let clearedCand = try await store2.historyStateString(forKey: "strap_asked_covered_candidate.v1:mg")
            let trimAfterB = try await store2.cursor(WhoopStore.strapTrimCursor)
            XCTAssertEqual(clearedHold, 0, variant)
            XCTAssertNil(clearedCand, variant)
            XCTAssertEqual(trimAfterB, Int(trimB), variant)

            // Follow with another verified block C and HISTORY_COMPLETE.
            await bf2.ingest(startFrame, origin: .dataChannel)
            for f in recordsC { await bf2.ingest(f, origin: .dataChannel) }
            let ansC = await bf2.take(endC, origin: .dataChannel)
            XCTAssertNil(ansC?.heldBecause, variant)
            XCTAssertEqual(ansC?.endData, tokenC.hexLower, variant)
            await bf2.ingest(completeFrame, origin: .dataChannel)
            XCTAssertFalse(bf2.holdsBack, variant)
            XCTAssertEqual(emittedAttempt2, [tokenB, tokenC], "\(variant): exact ACK B then C, zero second ACK A")
        }

        // 2. Exact repeat with outer sequence change alone retains existing exact-repeat behavior.
        do {
            let store = try await WhoopStore.inMemory()
            var acked: [[UInt8]] = []
            let bf = Backfiller(store: store, deviceId: "mg", ackTrim: { _, endData in acked.append(endData) })
            bf.begin(family: .whoop5)
            await bf.ingest(startFrame, origin: .dataChannel)
            for s in 0..<5 { await bf.ingest(try record(s), origin: .dataChannel) }
            let end1 = Self.paddedWhoop5End(trim: 1200, says: 5, unix: baseEndUnix, subsec: 0x0100, seq: 1)
            let end2DiffSeqOnly = Self.paddedWhoop5End(trim: 1200, says: 5, unix: baseEndUnix, subsec: 0x0100, seq: 9)
            let ans1 = await bf.take(end1, origin: .dataChannel)
            let ans2 = await bf.take(end2DiffSeqOnly, origin: .dataChannel)
            XCTAssertNil(ans1?.heldBecause)
            XCTAssertNil(ans2?.heldBecause, "outer sequence change alone must retain exact-repeat waiver")
            XCTAssertEqual(acked.count, 2)
        }
    }

    /// Equal trim (`readPointer == heldTrim`) WITHOUT prior covered-candidate proof MUST remain held across
    /// repeated retries for BOTH genuine 60/0 zero-frame loss and genuine 59/60 partial loss.
    func testEqualTrimWithoutPriorCoverageRemainsHeld() async throws {
        let startFrame = Self.framed([49, 0, 1, 0])
        let trimA: UInt32 = 2014
        let trimB: UInt32 = 2018
        let baseEndUnix = UInt32(start + 600)
        let recordsA = try (0..<59).map { try record($0) }
        let recordsB = try (100..<162).map { try record($0) }
        let endA = Self.paddedWhoop5End(trim: trimA, says: 60, unix: baseEndUnix, seq: 1)
        let endB = Self.paddedWhoop5End(trim: trimB, says: 62, unix: baseEndUnix + 120, seq: 2)

        for lossCase in ["zeroArrival60_0", "partial59_60"] {
            let store = try await WhoopStore.inMemory()
            var acked: [[UInt8]] = []
            let bfSeed = Backfiller(store: store, deviceId: "mg", ackTrim: { _, endData in acked.append(endData) })
            bfSeed.begin(family: .whoop5)
            await bfSeed.ingest(startFrame, origin: .dataChannel)
            if lossCase == "partial59_60" {
                for f in recordsA { await bfSeed.ingest(f, origin: .dataChannel) }
            }
            let seeded = await bfSeed.take(endA, origin: .dataChannel)
            XCTAssertEqual(seeded?.heldBecause, .frameMissed, lossCase)
            XCTAssertTrue(acked.isEmpty, lossCase)

            // Even with a fresh correlated GET_DATA_RANGE pinning readPointer == trimA, 5 retries of clean 62/62 B MUST HOLD.
            for retry in 1...5 {
                let bfRetry = Backfiller(store: store, deviceId: "mg", ackTrim: { _, endData in acked.append(endData) })
                bfRetry.begin(family: .whoop5, linkGeneration: retry + 1, attempt: UUID())
                bfRetry.recordFreshExternalRange(ExternalTrimRange(readPointer: trimA, writePointer: trimA + 90, capacity: 131_072))
                await bfRetry.ingest(startFrame, origin: .dataChannel)
                for f in recordsB { await bfRetry.ingest(f, origin: .dataChannel) }
                let retryAns = await bfRetry.take(endB, origin: .dataChannel)
                XCTAssertEqual(retryAns?.heldBecause, .frameMissed, "\(lossCase) retry \(retry) must hold B")
                XCTAssertEqual(retryAns?.stopSync, true, "\(lossCase) retry \(retry) must request stopSync")
                XCTAssertTrue(acked.isEmpty, "\(lossCase) retry \(retry) must emit 0 ACKs")
            }
        }
    }

    /// Mandatory negative controls for covered-candidate hold creation and clearance:
    /// WHOOP 4, intervening START, changed count, changed second token word, sentinel/short/padding-changed END,
    /// intervening body/loss/unknown coverage, unsubmitted/peek/mis-scoped receipt, cached/unmatched range,
    /// ambiguous wrap & capacity change, prior unresolved hold, legacy Build 11 hold without candidate proof,
    /// corrupt candidate JSON, newer receipt invalidation, live/unknown event substitution on B, and device switch.
    func testCoveredCandidateMandatoryNegativeControls() async throws {
        let startFrame = Self.framed([49, 0, 1, 0])
        let trimA: UInt32 = 3014
        let trimB: UInt32 = 3018
        let secondWordA: [UInt8] = [0x10, 0x00, 0x00, 0x00]
        let secondWordOther: [UInt8] = [0x20, 0x00, 0x00, 0x00]
        let baseEndUnix = UInt32(start + 600)
        let recsA = try (0..<5).map { try record($0) }
        let recsB = try (20..<25).map { try record($0) }
        let endA = Self.paddedWhoop5End(trim: trimA, secondWord: secondWordA, says: 5, unix: baseEndUnix, subsec: 0x0100, seq: 1)
        let endAClock = Self.paddedWhoop5End(trim: trimA, secondWord: secondWordA, says: 5, unix: baseEndUnix + 1, subsec: 0x0100, seq: 2)
        let endB = Self.paddedWhoop5End(trim: trimB, secondWord: secondWordA, says: 5, unix: baseEndUnix + 60, subsec: 0x0200, seq: 3)

        func runAndAssertBStaysHeld(
            label: String,
            freshRange: ExternalTrimRange? = ExternalTrimRange(readPointer: trimA, writePointer: trimA + 60, capacity: 131_072),
            setupAttempt1: @MainActor (WhoopStore, Backfiller) async throws -> Void,
            modifyBeforeAttempt2: (@MainActor (WhoopStore) async throws -> Void)? = nil,
            device2: String = "mg",
            bFrames: [[UInt8]]? = nil,
            bOrigins: [StrapFrameOrigin]? = nil,
            bEnd: [UInt8]? = nil,
            useCachedRangeOnly: Bool = false
        ) async throws {
            let store = try await WhoopStore.inMemory()
            var acked: [[UInt8]] = []
            let bf1 = Backfiller(store: store, deviceId: "mg", ackTrim: { _, endData in acked.append(endData) }, enableRawCapture: true)
            try await setupAttempt1(store, bf1)
            bf1.linkEnded()
            let ackCountAfter1 = acked.count
            try await modifyBeforeAttempt2?(store)

            let bf2 = Backfiller(store: store, deviceId: device2, ackTrim: { _, endData in acked.append(endData) }, enableRawCapture: true)
            if useCachedRangeOnly, let freshRange {
                bf2.rangeReadUnix = start + 650
                bf2.externalRange = freshRange
                bf2.begin(family: .whoop5, linkGeneration: 2, attempt: UUID())
            } else {
                bf2.begin(family: .whoop5, linkGeneration: 2, attempt: UUID())
                if let freshRange { bf2.recordFreshExternalRange(freshRange) }
            }
            await bf2.ingest(startFrame, origin: .dataChannel)
            let framesToSend = bFrames ?? recsB
            for (idx, f) in framesToSend.enumerated() {
                let orig = bOrigins.map { $0[idx] } ?? .dataChannel
                await bf2.ingest(f, origin: orig)
            }
            let ansB = await bf2.take(bEnd ?? endB, origin: .dataChannel)
            XCTAssertNotNil(ansB?.heldBecause, "\(label): successor B MUST remain held")
            XCTAssertNil(ansB?.endData, "\(label): successor B MUST emit 0 ACK")
            XCTAssertEqual(acked.count, ackCountAfter1, "\(label): no ACK may be emitted in attempt 2")
        }

        func seedSubmittedA(
            _ bf: Backfiller,
            priorRange: ExternalTrimRange? = ExternalTrimRange(readPointer: 3000, writePointer: 3050, capacity: 131_072)
        ) async {
            bf.begin(family: .whoop5, linkGeneration: 1, attempt: UUID())
            if let priorRange { bf.recordFreshExternalRange(priorRange) }
            await bf.ingest(startFrame, origin: .dataChannel)
            for f in recsA { await bf.ingest(f, origin: .dataChannel) }
            let ansA = await bf.take(endA, origin: .dataChannel)
            XCTAssertNil(ansA?.heldBecause)
            if let scope = bf.pendingHostAckSubmissionScope {
                let ok = bf.confirmHostAckSubmitted(
                    source: scope.source, generation: scope.generation, attempt: scope.attempt,
                    sequence: scope.sequence, revision: scope.revision, digest: scope.digest,
                    end: scope.end, rawDurable: bf.lastAckChunkRawDurable
                )
                XCTAssertTrue(ok)
            }
        }

        // 1. WHOOP 4 never gets covered-candidate clearance.
        do {
            let store = try await WhoopStore.inMemory()
            var acked: [[UInt8]] = []
            let bf1 = Backfiller(store: store, deviceId: "w4", ackTrim: { _, endData in acked.append(endData) }, enableRawCapture: true)
            bf1.begin(family: .whoop4, linkGeneration: 1, attempt: UUID())
            await bf1.ingest(frameFromPayload([], type: 49, seq: 0, cmd: 1), origin: .dataChannel)
            for s in 0..<5 { await bf1.ingest(Self.whoop4Record(unix: start + s), origin: .dataChannel) }
            let ans1 = await bf1.take(Self.whoop4End(trim: trimA, says: 5, unix: baseEndUnix), origin: .dataChannel)
            XCTAssertNil(ans1?.heldBecause)
            XCTAssertNil(bf1.pendingHostAckSubmissionScope, "WHOOP 4 must not produce covered receipt scope")
            let held1 = await bf1.take(Self.whoop4End(trim: trimA, says: 5, unix: baseEndUnix + 1, seq: 1), origin: .dataChannel)
            XCTAssertEqual(held1?.heldBecause, .frameMissed)

            let bf2 = Backfiller(store: store, deviceId: "w4", ackTrim: { _, endData in acked.append(endData) }, enableRawCapture: true)
            bf2.begin(family: .whoop4, linkGeneration: 2, attempt: UUID())
            bf2.recordFreshExternalRange(ExternalTrimRange(readPointer: trimA, writePointer: trimA + 60, capacity: 131_072))
            await bf2.ingest(frameFromPayload([], type: 49, seq: 0, cmd: 1), origin: .dataChannel)
            for s in 20..<25 { await bf2.ingest(Self.whoop4Record(unix: start + s), origin: .dataChannel) }
            let ans2 = await bf2.take(Self.whoop4End(trim: trimB, says: 5, unix: baseEndUnix + 60), origin: .dataChannel)
            XCTAssertEqual(ans2?.heldBecause, .frameMissed, "WHOOP 4 must never clear hold via covered candidate")
            XCTAssertEqual(acked.count, 1)
        }

        // 2. Intervening START between A and empty END.
        try await runAndAssertBStaysHeld(label: "interveningSTART", setupAttempt1: { _, bf1 in
            await seedSubmittedA(bf1)
            await bf1.ingest(startFrame, origin: .dataChannel)
            let held = await bf1.take(endAClock, origin: .dataChannel)
            XCTAssertEqual(held?.heldBecause, .frameMissed)
            XCTAssertEqual(held?.adjacentEndDiag?.startSinceAccepted, true)
        })

        // 3. Changed declared count.
        try await runAndAssertBStaysHeld(label: "changedDeclaredCount", setupAttempt1: { _, bf1 in
            await seedSubmittedA(bf1)
            let badCount = Self.paddedWhoop5End(trim: trimA, secondWord: secondWordA, says: 6, unix: baseEndUnix + 1, subsec: 0x0100, seq: 2)
            let held = await bf1.take(badCount, origin: .dataChannel)
            XCTAssertEqual(held?.heldBecause, .frameMissed)
        })

        // 4. Same page with changed second token word.
        try await runAndAssertBStaysHeld(label: "changedSecondWord", setupAttempt1: { _, bf1 in
            await seedSubmittedA(bf1)
            let diffSecond = Self.paddedWhoop5End(trim: trimA, secondWord: secondWordOther, says: 5, unix: baseEndUnix + 1, subsec: 0x0100, seq: 2)
            let held = await bf1.take(diffSecond, origin: .dataChannel)
            XCTAssertEqual(held?.heldBecause, .frameMissed)
            XCTAssertEqual(held?.adjacentEndDiag?.fullTokenEqual, false)
        })

        // 5. Sentinel unix (0 / UInt32.max), sentinel subsec (UInt16.max), altered trailing padding/length.
        for (tag, badEnd) in [
            ("sentinelUnixZero", Self.paddedWhoop5End(trim: trimA, secondWord: secondWordA, says: 5, unix: 0, subsec: 0x0100, seq: 2)),
            ("sentinelUnixMax", Self.paddedWhoop5End(trim: trimA, secondWord: secondWordA, says: 5, unix: UInt32.max, subsec: 0x0100, seq: 2)),
            ("sentinelSubsecMax", Self.paddedWhoop5End(trim: trimA, secondWord: secondWordA, says: 5, unix: baseEndUnix + 1, subsec: UInt16.max, seq: 2)),
            ("mismatchedPadding", Self.paddedWhoop5End(trim: trimA, secondWord: secondWordA, says: 5, unix: baseEndUnix + 1, subsec: 0x0100, seq: 2, trailingPad: [0, 0, 1])),
            ("unpaddedLength", Self.paddedWhoop5End(trim: trimA, secondWord: secondWordA, says: 5, unix: baseEndUnix + 1, subsec: 0x0100, seq: 2, trailingPad: [])),
        ] {
            try await runAndAssertBStaysHeld(label: tag, setupAttempt1: { _, bf1 in
                await seedSubmittedA(bf1)
                let held = await bf1.take(badEnd, origin: .dataChannel)
                XCTAssertEqual(held?.heldBecause, .frameMissed, tag)
            })
        }

        // 6. Intervening DATA_05 event, stray loss marker, or unknown caller coverage (`keptElsewhere == nil`).
        try await runAndAssertBStaysHeld(label: "interveningDataEvent", setupAttempt1: { _, bf1 in
            await seedSubmittedA(bf1)
            await bf1.ingest(Self.whoop5Event(kind: 29, seq: 5, unix: start + 10), origin: .dataChannel)
            let held = await bf1.take(endAClock, origin: .dataChannel)
            XCTAssertEqual(held?.heldBecause, .frameMissed)
        })
        try await runAndAssertBStaysHeld(label: "interveningLossMarker", setupAttempt1: { _, bf1 in
            await seedSubmittedA(bf1)
            await bf1.ingest([], origin: .dataChannel)
            let held = await bf1.take(endAClock, origin: .dataChannel)
            XCTAssertEqual(held?.heldBecause, .frameMissed)
        })
        try await runAndAssertBStaysHeld(label: "unknownCallerCoverage", setupAttempt1: { _, bf1 in
            await seedSubmittedA(bf1)
            bf1.judge(by: HistoryBasis(clock: nil, oldestUnix: nil, newestUnix: nil, nowUnix: start + 700, keptElsewhere: nil))
            let held = await bf1.take(endAClock, origin: .dataChannel)
            XCTAssertEqual(held?.heldBecause, .frameMissed)
        })

        // 7. Unsubmitted prior receipt (peek mode / consent off / declined ACK / mis-scoped confirmation).
        try await runAndAssertBStaysHeld(label: "hostNotSubmitted", setupAttempt1: { _, bf1 in
            bf1.begin(family: .whoop5, linkGeneration: 1, attempt: UUID())
            await bf1.ingest(startFrame, origin: .dataChannel)
            for f in recsA { await bf1.ingest(f, origin: .dataChannel) }
            let ansA = await bf1.take(endA, origin: .dataChannel)
            XCTAssertNil(ansA?.heldBecause)
            // Mis-scoped confirmation (rawDurable == false) must fail closed.
            if let scope = bf1.pendingHostAckSubmissionScope {
                XCTAssertFalse(bf1.confirmHostAckSubmitted(
                    source: scope.source, generation: scope.generation, attempt: scope.attempt,
                    sequence: scope.sequence, revision: scope.revision, digest: scope.digest,
                    end: scope.end, rawDurable: false
                ))
            }
            let held = await bf1.take(endAClock, origin: .dataChannel)
            XCTAssertEqual(held?.heldBecause, .frameMissed)
        })

        // 8. Cached (non-fresh) range MUST NOT clear candidate hold!
        try await runAndAssertBStaysHeld(
            label: "cachedRangeOnly",
            setupAttempt1: { _, bf1 in
                await seedSubmittedA(bf1)
                let held = await bf1.take(endAClock, origin: .dataChannel)
                XCTAssertEqual(held?.heldBecause, .frameMissed)
            },
            useCachedRangeOnly: true
        )

        // 9. Ambiguous wrap & capacity mismatch relative to priorRange, plus out-of-range incoming B.
        try await runAndAssertBStaysHeld(
            label: "ambiguousWrapPastPriorWrite",
            freshRange: ExternalTrimRange(readPointer: 1004, writePointer: 1010, capacity: 1024),
            setupAttempt1: { _, bf1 in
                let endWrapA = Self.paddedWhoop5End(trim: 1004, secondWord: secondWordA, says: 5, unix: baseEndUnix, subsec: 0x0100, seq: 1)
                let endWrapAClock = Self.paddedWhoop5End(trim: 1004, secondWord: secondWordA, says: 5, unix: baseEndUnix + 1, subsec: 0x0100, seq: 2)
                bf1.begin(family: .whoop5, linkGeneration: 1, attempt: UUID())
                bf1.recordFreshExternalRange(ExternalTrimRange(readPointer: 1000, writePointer: 1020, capacity: 1024))
                await bf1.ingest(startFrame, origin: .dataChannel)
                for f in recsA { await bf1.ingest(f, origin: .dataChannel) }
                _ = await bf1.take(endWrapA, origin: .dataChannel)
                if let scope = bf1.pendingHostAckSubmissionScope {
                    _ = bf1.confirmHostAckSubmitted(
                        source: scope.source, generation: scope.generation, attempt: scope.attempt,
                        sequence: scope.sequence, revision: scope.revision, digest: scope.digest,
                        end: scope.end, rawDurable: true
                    )
                }
                _ = await bf1.take(endWrapAClock, origin: .dataChannel)
            },
            bEnd: Self.paddedWhoop5End(trim: 1008, secondWord: secondWordA, says: 5, unix: baseEndUnix + 60, subsec: 0x0200, seq: 3)
        )
        try await runAndAssertBStaysHeld(
            label: "capacityMismatch",
            freshRange: ExternalTrimRange(readPointer: trimA, writePointer: trimA + 60, capacity: 65_536),
            setupAttempt1: { _, bf1 in
                await seedSubmittedA(bf1, priorRange: ExternalTrimRange(readPointer: 3000, writePointer: 3050, capacity: 131_072))
                _ = await bf1.take(endAClock, origin: .dataChannel)
            }
        )
        try await runAndAssertBStaysHeld(
            label: "incomingOutsideActiveRange",
            freshRange: ExternalTrimRange(readPointer: trimA, writePointer: trimA + 2, capacity: 131_072),
            setupAttempt1: { _, bf1 in
                await seedSubmittedA(bf1)
                _ = await bf1.take(endAClock, origin: .dataChannel)
            }
        )

        // 10. Legacy Build 11 hold (matching committed HistoryBlockReceipt cursor, ZERO candidate key) MUST remain held!
        try await runAndAssertBStaysHeld(
            label: "missingLegacyCandidateProof",
            setupAttempt1: { _, bf1 in
                await seedSubmittedA(bf1)
                _ = await bf1.take(endAClock, origin: .dataChannel)
            },
            modifyBeforeAttempt2: { store in
                try await store.setHistoryStateString(nil, forKey: "strap_asked_covered_candidate.v1:mg")
            }
        )

        // 11. Corrupt candidate JSON and newer receipt invalidation both degrade fail-closed.
        try await runAndAssertBStaysHeld(
            label: "corruptCandidateJSON",
            setupAttempt1: { _, bf1 in
                await seedSubmittedA(bf1)
                _ = await bf1.take(endAClock, origin: .dataChannel)
            },
            modifyBeforeAttempt2: { store in
                try await store.setHistoryStateString("{corrupt", forKey: "strap_asked_covered_candidate.v1:mg")
            }
        )
        try await runAndAssertBStaysHeld(
            label: "newerReceiptInvalidatesCandidate",
            setupAttempt1: { _, bf1 in
                await seedSubmittedA(bf1)
                _ = await bf1.take(endAClock, origin: .dataChannel)
            },
            modifyBeforeAttempt2: { store in
                _ = try await HistoryBlockReceipt.persist(
                    store: store, source: "mg", frames: [], rows: [:],
                    generation: 99, attempt: UUID(), sequence: 1, end: []
                )
            }
        )

        // 12. Live-only (.eventChannel) or .unknown event substitution on successor B MUST hold.
        let fourBPlusEv = Array(recsB.prefix(4)) + [Self.whoop5Event(kind: 29, seq: 9, unix: start + 24)]
        try await runAndAssertBStaysHeld(
            label: "unknownEventSubstitutionOnB",
            setupAttempt1: { _, bf1 in
                await seedSubmittedA(bf1)
                _ = await bf1.take(endAClock, origin: .dataChannel)
            },
            bFrames: fourBPlusEv,
            bOrigins: [.dataChannel, .dataChannel, .dataChannel, .dataChannel, .unknown]
        )
        try await runAndAssertBStaysHeld(
            label: "live04EventSubstitutionOnB",
            setupAttempt1: { _, bf1 in
                await seedSubmittedA(bf1)
                _ = await bf1.take(endAClock, origin: .dataChannel)
            },
            bFrames: fourBPlusEv,
            bOrigins: [.dataChannel, .dataChannel, .dataChannel, .dataChannel, .eventChannel]
        )

        // 13. Blocker 2: Missing Attempt-1 `priorRange` MUST fail closed to an ordinary hold (zero candidate).
        try await runAndAssertBStaysHeld(
            label: "missingAttempt1PriorRange",
            setupAttempt1: { store, bf1 in
                await seedSubmittedA(bf1, priorRange: nil)
                XCTAssertNil(bf1.pendingHostAckSubmissionScope, "missing Attempt-1 priorRange must not arm covered receipt scope")
                _ = await bf1.take(endAClock, origin: .dataChannel)
                let cand = try await store.historyStateString(forKey: "strap_asked_covered_candidate.v1:mg")
                XCTAssertNil(cand, "missing Attempt-1 priorRange must persist zero covered candidate")
            }
        )

        // 14. Blocker 2: Single-lap elapsed ceiling overrun (strap clock > capacity/72h) & backward `endUnix` fail closed!
        try await runAndAssertBStaysHeld(
            label: "strapClockExceedsSingleLapCeiling",
            setupAttempt1: { _, bf1 in
                await seedSubmittedA(bf1)
                _ = await bf1.take(endAClock, origin: .dataChannel)
            },
            bEnd: Self.paddedWhoop5End(trim: trimB, secondWord: secondWordA, says: 5, unix: baseEndUnix + 131_073, subsec: 0x0200, seq: 3)
        )
        try await runAndAssertBStaysHeld(
            label: "strapClockMovedBackward",
            setupAttempt1: { _, bf1 in
                await seedSubmittedA(bf1)
                _ = await bf1.take(endAClock, origin: .dataChannel)
            },
            bEnd: Self.paddedWhoop5End(trim: trimB, secondWord: secondWordA, says: 5, unix: baseEndUnix - 1, subsec: 0x0200, seq: 3)
        )
        // Small 1024-page ring: elapsed 1,500s > maxSingleLapSeconds(1024) = 1,024s -> rejected against full-lap alias!
        try await runAndAssertBStaysHeld(
            label: "smallRingFullLapElapsedCeiling",
            freshRange: ExternalTrimRange(readPointer: 100, writePointer: 120, capacity: 1024),
            setupAttempt1: { _, bf1 in
                let end100 = Self.paddedWhoop5End(trim: 100, secondWord: secondWordA, says: 5, unix: baseEndUnix, subsec: 0x0100, seq: 1)
                let end100Clock = Self.paddedWhoop5End(trim: 100, secondWord: secondWordA, says: 5, unix: baseEndUnix + 1, subsec: 0x0100, seq: 2)
                bf1.begin(family: .whoop5, linkGeneration: 1, attempt: UUID())
                bf1.recordFreshExternalRange(ExternalTrimRange(readPointer: 90, writePointer: 115, capacity: 1024))
                await bf1.ingest(startFrame, origin: .dataChannel)
                for f in recsA { await bf1.ingest(f, origin: .dataChannel) }
                _ = await bf1.take(end100, origin: .dataChannel)
                if let scope = bf1.pendingHostAckSubmissionScope {
                    _ = bf1.confirmHostAckSubmitted(
                        source: scope.source, generation: scope.generation, attempt: scope.attempt,
                        sequence: scope.sequence, revision: scope.revision, digest: scope.digest,
                        end: scope.end, rawDurable: true
                    )
                }
                _ = await bf1.take(end100Clock, origin: .dataChannel)
            },
            bEnd: Self.paddedWhoop5End(trim: 104, secondWord: secondWordA, says: 5, unix: baseEndUnix + 1_500, subsec: 0x0200, seq: 3)
        )

        // 15. Blocker 3: Valid B seconds paired with `subsec == 0xFFFF` sentinel MUST fail closed!
        try await runAndAssertBStaysHeld(
            label: "successorBSubsecSentinel",
            setupAttempt1: { _, bf1 in
                await seedSubmittedA(bf1)
                _ = await bf1.take(endAClock, origin: .dataChannel)
            },
            bEnd: Self.paddedWhoop5End(trim: trimB, secondWord: secondWordA, says: 5, unix: baseEndUnix + 60, subsec: UInt16.max, seq: 3)
        )
    }

    /// Blocker 1 + Blocker 2 (host wall-clock single-lap ceiling) + Blocker 6 (`mayClearHoldAndAdvanceTrim == false`):
    ///  1. Short B (61/62) observed while covered candidate A (+14) is active persists B's obligation atomically:
    ///     - weakened retry of B declaring 61/61 MUST STAY HELD,
    ///     - disjoint C at +22 MUST STAY HELD,
    ///     - partial external trim at +16 (past A=+14 but still <= B=+18) MUST STAY HELD,
    ///     - verified complete 62/62 B covering B's observed anchors clears cleanly!
    ///  2. Host wall clock advancing past single-lap ceiling (`> 131_072s`) fails closed even with valid strap clock.
    ///  3. `mayClearHoldAndAdvanceTrim = { false }` (peek mode) refuses to clear candidate hold or advance `strap_trim`.
    func testV4Blockers1ShortBObligation2WallCeilingAnd6HostGate() async throws {
        let startFrame = Self.framed([49, 0, 1, 0])
        let secondWordA: [UInt8] = [0x10, 0x00, 0x00, 0x00]
        let trimA: UInt32 = 4014
        let trimB: UInt32 = 4018
        let trimC: UInt32 = 4022
        let tokenA = Self.le32(Int(trimA)) + secondWordA
        let tokenB = Self.le32(Int(trimB)) + secondWordA
        let baseEndUnix = UInt32(start + 600)
        let recsA = try (0..<60).map { try record($0) }
        var framesB: [[UInt8]] = []
        for idx in 0..<60 {
            if idx == 30 {
                framesB.append(Self.whoop5Event(kind: 29, seq: 30, unix: start + 130))
                framesB.append(Self.whoop5Event(kind: 110, seq: 31, unix: start + 131))
            }
            framesB.append(try record(100 + idx))
        }
        let recsC = try (200..<205).map { try record($0) }
        let endA = Self.paddedWhoop5End(trim: trimA, secondWord: secondWordA, says: 60, unix: baseEndUnix, subsec: 0x1000, seq: 1)
        let endAClock = Self.paddedWhoop5End(trim: trimA, secondWord: secondWordA, says: 60, unix: baseEndUnix + 1, subsec: 0x1000, seq: 2)
        let endB62 = Self.paddedWhoop5End(trim: trimB, secondWord: secondWordA, says: 62, unix: baseEndUnix + 120, subsec: 0x2000, seq: 3)
        let endB61Weakened = Self.paddedWhoop5End(trim: trimB, secondWord: secondWordA, says: 61, unix: baseEndUnix + 130, subsec: 0x2001, seq: 4)
        let endC = Self.paddedWhoop5End(trim: trimC, secondWord: secondWordA, says: 5, unix: baseEndUnix + 140, subsec: 0x2002, seq: 5)

        // Part 1: Blocker 1 — short B (61/62) cannot be skipped by weakened 61/61 B, disjoint C, or partial ext trim.
        do {
            let store = try await WhoopStore.inMemory()
            var acked: [[UInt8]] = []
            let bf1 = Backfiller(store: store, deviceId: "mg", ackTrim: { _, endData in acked.append(endData) }, enableRawCapture: true)
            bf1.begin(family: .whoop5, linkGeneration: 1, attempt: UUID())
            bf1.recordFreshExternalRange(ExternalTrimRange(readPointer: 4000, writePointer: 4090, capacity: 131_072))
            await bf1.ingest(startFrame, origin: .dataChannel)
            for f in recsA { await bf1.ingest(f, origin: .dataChannel) }
            let ansA = await bf1.take(endA, origin: .dataChannel)
            XCTAssertNil(ansA?.heldBecause)
            let scopeA = try XCTUnwrap(bf1.pendingHostAckSubmissionScope)
            XCTAssertTrue(bf1.confirmHostAckSubmitted(
                source: scopeA.source, generation: scopeA.generation, attempt: scopeA.attempt,
                sequence: scopeA.sequence, revision: scopeA.revision, digest: scopeA.digest,
                end: tokenA, rawDurable: true
            ))
            let heldA = await bf1.take(endAClock, origin: .dataChannel)
            XCTAssertEqual(heldA?.heldBecause, .frameMissed)
            bf1.linkEnded()

            // Fresh Attempt 2: short B arrives (61 of 62) -> persists B's obligation atomically on candidate A!
            let bfShort = Backfiller(store: store, deviceId: "mg", ackTrim: { _, endData in acked.append(endData) }, enableRawCapture: true)
            bfShort.begin(family: .whoop5, linkGeneration: 2, attempt: UUID())
            bfShort.recordFreshExternalRange(ExternalTrimRange(readPointer: trimA, writePointer: trimA + 90, capacity: 131_072))
            await bfShort.ingest(startFrame, origin: .dataChannel)
            for f in framesB.dropLast() { await bfShort.ingest(f, origin: .dataChannel) }
            let ansShortB = await bfShort.take(endB62, origin: .dataChannel)
            XCTAssertEqual(ansShortB?.heldBecause, .frameMissed)
            XCTAssertEqual(acked, [tokenA])
            bfShort.linkEnded()

            // Attempt 3: weakened retry of B claiming 61/61 MUST STAY HELD!
            let bfWeak = Backfiller(store: store, deviceId: "mg", ackTrim: { _, endData in acked.append(endData) }, enableRawCapture: true)
            bfWeak.begin(family: .whoop5, linkGeneration: 3, attempt: UUID())
            bfWeak.recordFreshExternalRange(ExternalTrimRange(readPointer: trimA, writePointer: trimA + 90, capacity: 131_072))
            await bfWeak.ingest(startFrame, origin: .dataChannel)
            for f in framesB.dropLast() { await bfWeak.ingest(f, origin: .dataChannel) }
            let ansWeak = await bfWeak.take(endB61Weakened, origin: .dataChannel)
            XCTAssertEqual(ansWeak?.heldBecause, .frameMissed, "weakened 61/61 retry of short B must NOT clear hold")
            XCTAssertEqual(acked, [tokenA])
            bfWeak.linkEnded()

            // Attempt 4: disjoint clean C at +22 MUST STAY HELD!
            let bfC = Backfiller(store: store, deviceId: "mg", ackTrim: { _, endData in acked.append(endData) }, enableRawCapture: true)
            bfC.begin(family: .whoop5, linkGeneration: 4, attempt: UUID())
            bfC.recordFreshExternalRange(ExternalTrimRange(readPointer: trimA, writePointer: trimA + 90, capacity: 131_072))
            await bfC.ingest(startFrame, origin: .dataChannel)
            for f in recsC { await bfC.ingest(f, origin: .dataChannel) }
            let ansC = await bfC.take(endC, origin: .dataChannel)
            XCTAssertEqual(ansC?.heldBecause, .frameMissed, "disjoint C at +22 must NOT skip short B obligation")
            XCTAssertEqual(acked, [tokenA])
            bfC.linkEnded()

            // Attempt 5: partial external trim at +16 (past A=+14, but B=+18 is STILL in [16, +90)) MUST STAY HELD!
            let bfPartialExt = Backfiller(store: store, deviceId: "mg", ackTrim: { _, endData in acked.append(endData) }, enableRawCapture: true)
            bfPartialExt.begin(family: .whoop5, linkGeneration: 5, attempt: UUID())
            bfPartialExt.recordFreshExternalRange(ExternalTrimRange(readPointer: trimA + 2, writePointer: trimA + 90, capacity: 131_072))
            await bfPartialExt.ingest(startFrame, origin: .dataChannel)
            for f in recsC { await bfPartialExt.ingest(f, origin: .dataChannel) }
            let ansPartialExt = await bfPartialExt.take(endC, origin: .dataChannel)
            XCTAssertEqual(ansPartialExt?.heldBecause, .frameMissed, "external trim past A but not past B must NOT drop B obligation")
            XCTAssertEqual(acked, [tokenA])
            bfPartialExt.linkEnded()

            // Attempt 6: Blocker 6 host gate (`mayClearHoldAndAdvanceTrim == false`) MUST NOT clear hold or advance trim!
            let bfPeek = Backfiller(store: store, deviceId: "mg", ackTrim: { _, endData in acked.append(endData) }, enableRawCapture: true)
            bfPeek.mayClearHoldAndAdvanceTrim = { false }
            bfPeek.begin(family: .whoop5, linkGeneration: 6, attempt: UUID())
            bfPeek.recordFreshExternalRange(ExternalTrimRange(readPointer: trimA, writePointer: trimA + 90, capacity: 131_072))
            await bfPeek.ingest(startFrame, origin: .dataChannel)
            for f in framesB { await bfPeek.ingest(f, origin: .dataChannel) }
            let ansPeek = await bfPeek.take(endB62, origin: .dataChannel)
            XCTAssertEqual(ansPeek?.heldBecause, .rawNotStored, "disabled host ACK gate must withhold clearance")
            let holdAfterPeek = try await store.cursor("strap_asked_block:mg")
            let trimAfterPeek = try await store.cursor(WhoopStore.strapTrimCursor)
            XCTAssertNotEqual(holdAfterPeek ?? 0, 0, "peek retry must keep persisted hold intact")
            XCTAssertEqual(trimAfterPeek, Int(trimA), "peek retry must NOT advance strap_trim")
            XCTAssertEqual(acked, [tokenA])
            bfPeek.linkEnded()

            // Attempt 7: Complete 62/62 B with active host gate clears both A and B's obligation atomically!
            let bfComplete = Backfiller(store: store, deviceId: "mg", ackTrim: { _, endData in acked.append(endData) }, enableRawCapture: true)
            bfComplete.begin(family: .whoop5, linkGeneration: 7, attempt: UUID())
            bfComplete.recordFreshExternalRange(ExternalTrimRange(readPointer: trimA, writePointer: trimA + 90, capacity: 131_072))
            await bfComplete.ingest(startFrame, origin: .dataChannel)
            for f in framesB { await bfComplete.ingest(f, origin: .dataChannel) }
            let ansFullB = await bfComplete.take(endB62, origin: .dataChannel)
            XCTAssertNil(ansFullB?.heldBecause, "verified complete 62/62 B covering B's anchors must clear hold cleanly")
            XCTAssertEqual(ansFullB?.endData, tokenB.hexLower)
            XCTAssertEqual(acked, [tokenA, tokenB])
            let finalHold = try await store.cursor("strap_asked_block:mg")
            let finalTrim = try await store.cursor(WhoopStore.strapTrimCursor)
            let finalCand = try await store.historyStateString(forKey: "strap_asked_covered_candidate.v1:mg")
            XCTAssertEqual(finalHold, 0)
            XCTAssertEqual(finalTrim, Int(trimB))
            XCTAssertNil(finalCand)
        }

        // Part 2: Blocker 2 host wall-clock ceiling (`nowUnix - createdAtUnix > maxSingleLapSeconds`) fails closed!
        do {
            let store = try await WhoopStore.inMemory()
            var acked: [[UInt8]] = []
            let t0 = Date(timeIntervalSince1970: TimeInterval(start + 1_000))
            let tStale = Date(timeIntervalSince1970: TimeInterval(start + 1_000 + 200_000)) // > 131_072s ceiling!
            let bf1 = Backfiller(store: store, sessionClock: .fixed(instant: t0, zone: .gmt), deviceId: "mg",
                                 ackTrim: { _, endData in acked.append(endData) }, enableRawCapture: true)
            bf1.begin(family: .whoop5, linkGeneration: 1, attempt: UUID())
            bf1.recordFreshExternalRange(ExternalTrimRange(readPointer: 4000, writePointer: 4090, capacity: 131_072))
            await bf1.ingest(startFrame, origin: .dataChannel)
            for f in recsA { await bf1.ingest(f, origin: .dataChannel) }
            _ = await bf1.take(endA, origin: .dataChannel)
            let scope = try XCTUnwrap(bf1.pendingHostAckSubmissionScope)
            XCTAssertTrue(bf1.confirmHostAckSubmitted(
                source: scope.source, generation: scope.generation, attempt: scope.attempt,
                sequence: scope.sequence, revision: scope.revision, digest: scope.digest,
                end: tokenA, rawDurable: true
            ))
            _ = await bf1.take(endAClock, origin: .dataChannel)
            bf1.linkEnded()

            let bfStale = Backfiller(store: store, sessionClock: .fixed(instant: tStale, zone: .gmt), deviceId: "mg",
                                     ackTrim: { _, endData in acked.append(endData) }, enableRawCapture: true)
            bfStale.begin(family: .whoop5, linkGeneration: 2, attempt: UUID())
            bfStale.recordFreshExternalRange(ExternalTrimRange(readPointer: trimA, writePointer: trimA + 90, capacity: 131_072))
            await bfStale.ingest(startFrame, origin: .dataChannel)
            for f in framesB { await bfStale.ingest(f, origin: .dataChannel) }
            let staleAns = await bfStale.take(endB62, origin: .dataChannel)
            XCTAssertEqual(staleAns?.heldBecause, .frameMissed, "stale host wall clock beyond single-lap ceiling MUST fail closed")
            XCTAssertEqual(acked, [tokenA])
        }
    }
}
