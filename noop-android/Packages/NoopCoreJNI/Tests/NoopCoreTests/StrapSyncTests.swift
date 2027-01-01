import XCTest
@testable import NoopCore
import StrandCore
import WhoopProtocol
import WhoopStore

/// The new history calls as Android will drive them, with the frames of a WHOOP MG, a store and an archive on disk.
/// The strap may be told only with bytes that the core gave, and it gives them only for a block that is kept whole.
final class StrapSyncTests: XCTestCase {
    private var folder: URL!
    private var archives: RawHistoryArchives { RawHistoryArchives(root: folder.appendingPathComponent("files")) }
    private var storePath: String { folder.appendingPathComponent("core.sqlite").path }

    override func setUpWithError() throws {
        now = Int(Date().timeIntervalSince1970)
        let directory = FileManager.default.temporaryDirectory.appendingPathComponent("sync-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        folder = directory
        let path = storePath
        addTeardownBlock {
            try await Self.closeSession(at: path)
            try FileManager.default.removeItem(at: directory)
        }
        XCTAssertEqual(open(), 0)
        _ = try XCTUnwrap(ShadowSession.activeStore(forPath: path))
    }

    private static func closeSession(at path: String) async throws {
        guard let session = ShadowSession.storeAndPath, session.path == path else { return }
        // open() queues replay. stop() alone lets that worker consume the next clock answer.
        let drained = await Task.detached { ShadowSession.awaitQueuedEvents() }.value
        XCTAssertTrue(drained, "Expected the fixture's queued replay and sync events to finish")
        guard ShadowSession.storeAndPath?.store === session.store else {
            return XCTFail("The strap fixture lost its session while draining")
        }
        ShadowSession.stop()
        #if !os(Android)
        ShadowSession.detachReader()
        #endif
        try session.store.close()
    }

    private func open(calls: Int32 = ShadowSession.strapCalls) -> Int32 {
        ShadowSession.open(path: storePath, deviceId: "mg",
                           archiveRoot: folder.appendingPathComponent("files").path, appVersion: "1", calls: calls)
    }

    // MARK: - Frames

    /// Of the run of each test (`setUpWithError`). XCTest makes every test before it runs the first one.
    private var now = 0
    private let v18 = "aa01740001003fb12f1280733d8401b69f266a66460066025a0265020000000000007b0a8d656463ff0012163cf6a439bf2924fd3ed763fe3e3200aa000000000000000000f7000901f10b0007010c020c00000000000000000000000000000000000000000000000100656f1e1e0000009d61a7c00000003e862817"

    private func le32(_ value: Int) -> [UInt8] { (0..<4).map { UInt8((value >> (8 * $0)) & 0xff) } }

    /// A whole record with a heart rate that says another time: the four bytes at 15, and a checksum that fits them.
    private func record(saying unix: Int) throws -> [UInt8] {
        var frame = try XCTUnwrap(RawHistoryArchive.frame(hex: v18))
        frame.replaceSubrange(15..<19, with: le32(unix))
        frame.replaceSubrange((frame.count - 4)..., with: le32(Int(crc32(Array(frame[8..<(frame.count - 4)])))))
        return frame
    }

    private func brokenRecord() throws -> [UInt8] {
        var frame = try record(saying: now - 30)
        frame[40] ^= 0xFF
        return frame
    }

    /// `second` is the second half of the eight bytes. An END without it cannot tell the strap anything. `frames` is how many
    /// frames the strap says the block has, and 0 says nothing.
    private func end(trim: Int, second: [UInt8] = [1, 2, 3, 4], frames: Int = 0) -> [UInt8] {
        framed([UInt8(49), 0, 2] + le32(now) + [0, 0] + le32(frames) + le32(trim) + second)
    }

    private func wristOff(saying unix: Int) -> [UInt8] { framed([UInt8(48), 1, 10, 0] + le32(unix) + [0, 0, 0, 0]) }

    private func framed(_ inner: [UInt8]) -> [UInt8] {
        let header: [UInt8] = [0xAA, 1, UInt8(inner.count + 4), 0, 1, 0]
        let crc = crc16Modbus(header)
        return header + [UInt8(truncatingIfNeeded: crc), UInt8(crc >> 8)] + inner + le32(Int(crc32(inner)))
    }

    // MARK: - Calls

    private func begin(_ sync: Int64) -> Bool {
        ShadowSession.syncBegin(sync, whoop5: true, continued: false, offWrist: false)
    }

    private func give(_ sync: Int64, _ block: Int64, _ frame: [UInt8]?, clock: ClockRef? = nil,
                      kept: Int? = nil, origin: StrapFrameOrigin = .unknown) -> ShadowSession.FrameKind {
        ShadowSession.syncFrame(sync, block: block, frame: frame,
                                basis: HistoryBasis(clock: clock, oldestUnix: nil, newestUnix: nil, nowUnix: now, keptElsewhere: kept),
                                origin: origin)
    }

    private func answer(_ sync: Int64, _ block: Int64) async -> HistoryBlockAnswer {
        await Task.detached { ShadowSession.syncAnswer(sync, block: block, timeout: 10) }.value
    }

    private func finish(_ sync: Int64) async -> HistorySyncAnswer? {
        await Task.detached { ShadowSession.syncEnd(sync, timeout: 10) }.value
    }

    private func heartRates() async throws -> [Int] {
        let store = try XCTUnwrap(ShadowSession.storeAndPath?.store)
        return try await store.hrSamples(deviceId: "mg", from: 0, to: Int.max, limit: 100).map(\.ts)
    }

    // MARK: - Tests

    func testTheBytesComeOnlyWhenEveryFrameIsARowOrInTheArchive() async throws {
        let nextYear = try record(saying: now + 365 * 86_400), broken = try brokenRecord()
        let intactThird = try record(saying: now - 30)
        func firstBlock(of sync: Int64, third: [UInt8]) async throws -> HistoryBlockAnswer {
            XCTAssertTrue(begin(sync))
            XCTAssertEqual(give(sync, 1, try record(saying: now - 60)), .record)
            XCTAssertEqual(give(sync, 1, nextYear), .record)
            XCTAssertEqual(give(sync, 1, third), third == broken ? .broken : .record)
            XCTAssertEqual(give(sync, 1, end(trim: 42)), .end)
            return await answer(sync, 1)
        }
        // Unresolved damage holds on first sight AND on repeated damaged retry; ACK only after verified intact replay.
        let first = try await firstBlock(of: 1, third: broken)
        XCTAssertEqual(first.heldBecause, .frameBroken)
        XCTAssertNil(first.endData)
        XCTAssertEqual(first.found.newRows["hr"], 1)
        XCTAssertFalse(first.stalled)
        _ = await finish(1)
        let repeatedBroken = try await firstBlock(of: 2, third: broken)
        XCTAssertEqual(repeatedBroken.heldBecause, .frameBroken)
        XCTAssertNil(repeatedBroken.endData)
        _ = await finish(2)
        let whole = try await firstBlock(of: 3, third: intactThird)
        XCTAssertEqual(whole.endData, (le32(42) + [1, 2, 3, 4]).hexLower)
        XCTAssertEqual(whole.found.frames, 3)
        XCTAssertEqual(whole.found.newRows["hr"], 1)
        XCTAssertEqual(whole.found.leftOut.counts, ["impossibleDate": 1])
        XCTAssertEqual(whole.found.records, 2)
        XCTAssertEqual(whole.found.layouts, ["v18": 3], "the one with an impossible date is intact as well")
        XCTAssertEqual(whole.found.firstLayout, 18)
        XCTAssertFalse(whole.stalled)
        XCTAssertTrue(whole.log.contains { $0.contains("layout v18") }, "the strap log gets what the core wrote")
        // What Kotlin takes apart (`StrapBlockAnswer`).
        let wire = try XCTUnwrap(JSONSerialization.jsonObject(with: Data(CoreRead.json(whole).utf8)) as? [String: Any])
        let verdict = wire["verdict"] as? [String: Any], found = wire["found"] as? [String: Any]
        XCTAssertEqual((verdict?["tell"] as? [String: Any])?["endData"] as? String, whole.endData)
        XCTAssertEqual(found?["frames"] as? Int, 3)
        XCTAssertEqual((found?["readRows"] as? [String: Int])?["hr"], 2)
        XCTAssertEqual((found?["leftOut"] as? [String: Any])?["counts"] as? [String: Int], whole.found.leftOut.counts)
        XCTAssertEqual(found?["oldestSec"] as? Int, now - 61, "the first of the record's two beats ended a second before it")
        XCTAssertEqual(found?["newestSec"] as? Int, now - 30)
        let stored = try await heartRates()
        XCTAssertEqual(stored, [now - 60, now - 30])
        let archive = archives.archive(for: "mg")
        XCTAssertEqual(archive.readAll().map(\.frame), [broken])
        XCTAssertEqual(try archive.undatedFiles().flatMap { try RawHistoryArchive.records(in: $0) }.map(\.frame), [nextYear])

        // The archive cannot be written any more: a file stands where its folder was.
        let place = archives.directory(for: "mg")
        try FileManager.default.removeItem(at: place)
        XCTAssertTrue(FileManager.default.createFile(atPath: place.path, contents: nil))
        XCTAssertEqual(give(3, 2, nextYear), .record)
        XCTAssertEqual(give(3, 2, end(trim: 43)), .end)
        let unkept = await answer(3, 2)
        XCTAssertNil(unkept.endData)
        XCTAssertEqual(unkept.heldBecause, .notArchived)
        XCTAssertTrue(unkept.stalled)
        XCTAssertTrue(CoreRead.json(unkept).contains(#""verdict":{"held":{"because":"notArchived"}}"#))
        // Telling the strap about the next block would free the one before it as well.
        XCTAssertEqual(give(3, 3, try record(saying: now - 50)), .record)
        XCTAssertEqual(give(3, 3, end(trim: 44)), .end)
        let after = await answer(3, 3)
        XCTAssertNil(after.endData)
        XCTAssertEqual(after.heldBecause, .earlierBlockHeld)

        let all = await finish(3)
        XCTAssertEqual(all?.blocks, 3)
        XCTAssertEqual(all?.newRows["hr"], 2)
        XCTAssertEqual(all?.log.filter { $0.hasPrefix("Backfill: session persisted ") }.count, 1)
        XCTAssertEqual(all?.leftOut.total, 1, "the block that is held comes again and is counted then")
        XCTAssertEqual(all?.stalled, true)
    }

    /// What the strap's clock said while a record without a day came is the best evidence there will be for its day.
    func testTheStrapsClockStandsWithARecordThatHasNoDay() async throws {
        let nextYear = try record(saying: now + 365 * 86_400), clock = ClockRef(device: now - 40, wall: now)
        func kept() throws -> [RawHistoryArchive.Record] {
            try archives.archive(for: "mg").undatedFiles().flatMap { try RawHistoryArchive.records(in: $0) }
        }
        XCTAssertTrue(begin(1))
        XCTAssertEqual(give(1, 1, nextYear), .record)
        XCTAssertEqual(give(1, 1, end(trim: 42)), .end)
        let unread = await answer(1, 1)
        XCTAssertNotNil(unread.endData)
        XCTAssertEqual(try kept().map(\.clock), [nil])
        let first = await finish(1)
        XCTAssertEqual(first?.blocksWithoutClock, 1)

        // The strap sends the block again, and this time it has said what its clock reads.
        XCTAssertTrue(begin(2))
        XCTAssertEqual(give(2, 1, nextYear), .record)
        XCTAssertEqual(give(2, 1, end(trim: 42), clock: clock), .end)
        let read = await answer(2, 1)
        XCTAssertNotNil(read.endData)
        XCTAssertEqual(try kept().map(\.clock), [nil, clock])
        let second = await finish(2)
        XCTAssertEqual(second?.blocksWithoutClock, 0)
    }

    /// What the page says when the strap keeps handing over nothing. A look without acknowledgement ends there too.
    func testWhatIsSaidAboutAStrapThatHandsOverNothing() async throws {
        func said(_ asked: String) async throws -> [String: Any] {
            let answer = await CoreCall.run("history.aboutNothing", asked)
            return try XCTUnwrap(JSONSerialization.jsonObject(with: Data(answer.utf8)) as? [String: Any])
        }
        let old = try await said(#"{"now":\#(now),"newest":\#(now - 24 * 86_400),"noFlashCursor":true}"#)
        XCTAssertTrue((old["text"] as? String ?? "").contains("24 days old"))
        XCTAssertNotNil(old["line"])
        let noPlace = try await said(#"{"now":\#(now),"noFlashCursor":true}"#)
        XCTAssertEqual(noPlace["text"] as? String, Backfiller.noFlashCursorBanner)
        XCTAssertNil(noPlace["line"])
        let lastNight = try await said(#"{"now":\#(now),"newest":\#(now - 3_600),"noFlashCursor":false}"#)
        XCTAssertEqual(lastNight["text"] as? String, Backfiller.noSensorRecordsBanner)
        for one in [old, noPlace, lastNight] { XCTAssertFalse((one["text"] as? String ?? "Synced").contains("Synced")) }
    }

    func testAndroidAsksTheSameRuleBeforeItSetsTheClock() async throws {
        func ask(_ asked: [String: Any]) async throws -> [String: Any] {
            let json = String(decoding: try JSONSerialization.data(withJSONObject: asked), as: UTF8.self)
            let answer = await CoreCall.run("clock.answer", json)
            return try XCTUnwrap(JSONSerialization.jsonObject(with: Data(answer.utf8)) as? [String: Any])
        }
        let twoHours = try await ask(["now": now, "strapClock": now - 7_200])
        XCTAssertEqual(twoHours["answer"] as? String, "askFirst")
        XCTAssertEqual(twoHours["differenceSec"] as? Int, 7_200)
        let beforePairing = try await ask(["now": now, "strapClock": now - 7_200, "firstPaired": now - 60])
        XCTAssertEqual(beforePairing["answer"] as? String, "set")
        let question = try XCTUnwrap(twoHours["question"] as? [String: Any])
        XCTAssertTrue((question["body"] as? String ?? "").contains("2 h 0 min behind"))
        let silent = try await ask(["now": now, "timesAsked": 1])
        XCTAssertEqual(silent["answer"] as? String, "notRead")
        XCTAssertEqual(silent["askAgain"] as? Bool, true)
        let gaveUp = try await ask(["now": now, "timesAsked": 4])
        XCTAssertEqual(gaveUp["askAgain"] as? Bool, false)
        let nothing = try await ask([:])
        XCTAssertEqual(nothing["error"] as? String, "invalidRequest")
    }

    /// Android asks what to do about the clock as soon as the strap is linked, sets it, and hands over none with the history. The
    /// store may not be open yet when it asks.
    func testAClockThatWasLostAndSetBeforeTheStoreWasOpenDatesTheHistory() async throws {
        try await Self.closeSession(at: storePath)
        guard ShadowSession.storeAndPath == nil else { return XCTFail("Expected no reader before clock.answer") }
        let asked = #"{"now":\#(now - 100),"strapClock":50000,"deviceId":"mg","timesAsked":1}"#
        let set = await CoreCall.run("clock.answer", asked)
        XCTAssertTrue(set.contains(#""answer":"set""#), "Expected the pre-open clock answer to request a reset")
        XCTAssertEqual(open(), 0)
        let store = try XCTUnwrap(ShadowSession.activeStore(forPath: storePath))

        for sync in Int64(1)...2 {
            XCTAssertTrue(begin(sync), "sync \(sync)")
            XCTAssertEqual(give(sync, 1, try record(saying: 40_000)), .record, "sync \(sync)")
            XCTAssertEqual(give(sync, 1, end(trim: 42)), .end, "sync \(sync)")
            let stored = await answer(sync, 1)
            let context = "sync \(sync), leftOut \(stored.found.leftOut.counts)"
            XCTAssertEqual(stored.found.leftOut.total, 0, context)
            let all = await finish(sync)
            XCTAssertEqual(all?.blocksWithoutClock, 0, context)
            let clocks = try await StrapTimes.of("mg", in: store, now: now)
            XCTAssertTrue(clocks.readings.contains(.init(device: 50_000, wall: now - 100)), context)
            let rows = try await heartRates()
            XCTAssertEqual(rows.count, 1, "the same block again is the same row, \(context)")
            XCTAssertLessThanOrEqual(abs((rows.first ?? 0) - (now - 10_100)), 150, context)
        }
    }

    func testAShortEndStoresItsRowsAndTellsTheStrapNothing() async throws {
        XCTAssertTrue(begin(1))
        XCTAssertEqual(give(1, 1, try record(saying: now - 60)), .record)
        XCTAssertEqual(give(1, 1, end(trim: 42, second: [])), .end)
        XCTAssertEqual(give(1, 2, try record(saying: now - 50)), .record)
        XCTAssertEqual(give(1, 2, end(trim: 43)), .end)
        for block in Int64(1)...2 {
            let held = await answer(1, block)
            XCTAssertNil(held.endData)
            XCTAssertEqual(held.heldBecause, .shortEnd)
        }
        let stored = try await heartRates()
        XCTAssertEqual(stored, [now - 60, now - 50])
    }

    func testAFrameThatGotLostEndsTheSync() async throws {
        XCTAssertTrue(begin(1))
        XCTAssertEqual(give(1, 1, try record(saying: now - 60)), .record)
        XCTAssertEqual(give(1, 1, nil), .refused)
        XCTAssertEqual(give(1, 1, end(trim: 42)), .refused)
        let lost = await answer(1, 1)
        XCTAssertNil(lost.endData)
        XCTAssertEqual(lost.heldBecause, .syncOver)
        // The next sync is not touched by it, and the old number is worth nothing any more.
        XCTAssertTrue(begin(2))
        XCTAssertEqual(give(1, 1, end(trim: 42)), .refused)
        XCTAssertEqual(give(2, 1, end(trim: 42)), .end)
        let told = await answer(2, 1)
        XCTAssertNotNil(told.endData)
        let unknown = await answer(2, 9)
        XCTAssertEqual(unknown.heldBecause, .unknownBlock)
        let none = await finish(1)
        XCTAssertNil(none)
    }

    /// An empty frame is one that did not become any. It holds its block, unless the block has every frame that its END says:
    /// those the core got, and those Kotlin kept for itself.
    func testTheStrapsNumberIsHeldAgainstWhatTheCoreGotAndWhatKotlinKept() async throws {
        XCTAssertTrue(begin(1))
        XCTAssertEqual(give(1, 1, try record(saying: now - 60)), .record)
        XCTAssertEqual(give(1, 1, []), .broken)
        XCTAssertEqual(give(1, 1, try record(saying: now - 59)), .record)
        XCTAssertEqual(give(1, 1, end(trim: 1, frames: 3), kept: 1), .end)
        let whole = await answer(1, 1)
        XCTAssertNotNil(whole.endData)
        XCTAssertTrue(whole.log.contains { $0.hasPrefix("Frames: ") })
        XCTAssertEqual(give(1, 2, try record(saying: now - 58)), .record)
        XCTAssertEqual(give(1, 2, end(trim: 2, frames: 3), kept: 1), .end)
        let short = await answer(1, 2)
        XCTAssertEqual(short.heldBecause, .frameMissed)
        XCTAssertEqual(short.found.newRows["hr"], 1, "what came is stored")

        // The same block again, with a record that did not come before.
        XCTAssertTrue(begin(2))
        XCTAssertEqual(give(2, 1, try record(saying: now - 57)), .record)
        XCTAssertEqual(give(2, 1, []), .broken)
        XCTAssertEqual(give(2, 1, end(trim: 3, frames: 3)), .end)
        let uncounted = await answer(2, 1)
        XCTAssertEqual(uncounted.heldBecause, .frameMissed, "nobody counted, so the block cannot be known to be whole")
    }

    /// An event that comes during a sync goes into the block and the live way. The link drops, and the block with it. The strap's
    /// clock is two hours behind, and Android says so with the frame.
    func testAnEventOfASyncThatBrokeOffIsKeptWithTheRightTimeAndStandsOnce() async throws {
        func store(_ frames: [[String: Any]]) async throws -> [String: Any] {
            let asked: [String: Any] = ["deviceId": "mg", "family": "whoop5", "frames": frames]
            let answer = await CoreCall.run("live.storeFrames", String(decoding: try JSONSerialization.data(withJSONObject: asked), as: UTF8.self))
            return try XCTUnwrap(JSONSerialization.jsonObject(with: Data(answer.utf8)) as? [String: Any])
        }
        func events() async throws -> [Int] {
            let store = try XCTUnwrap(ShadowSession.storeAndPath?.store)
            return try await store.events(deviceId: "mg", from: now - 86_400, to: now + 86_400, limit: 100).map(\.ts)
        }
        let event = wristOff(saying: now - 7_200 - 60)
        let sent: [String: Any] = ["hex": event.hexLower, "receivedAtSec": now - 60, "clockBehindSec": 7_200]
        XCTAssertTrue(begin(1))
        XCTAssertEqual(give(1, 1, event), .record)
        let first = try await store([sent])
        XCTAssertEqual(first["newRows"] as? [String: Int], ["events": 1])
        _ = await finish(1)
        let kept = try await events()
        XCTAssertEqual(kept, [now - 60])

        // The clock was set since. What an earlier start of the app left is asked for together with what came after that.
        let later: [String: Any] = ["hex": wristOff(saying: now).hexLower, "receivedAtSec": now]
        let again = try await store([sent, later])
        XCTAssertEqual(again["readRows"] as? [String: Int], ["events": 2])
        XCTAssertEqual(again["newRows"] as? [String: Int], ["events": 1])

        // The strap sends the block again.
        XCTAssertTrue(begin(2))
        XCTAssertEqual(give(2, 1, event), .record)
        XCTAssertEqual(give(2, 1, end(trim: 42)), .end)
        let told = await answer(2, 1)
        XCTAssertNotNil(told.endData)
        let once = try await events()
        XCTAssertEqual(once, [now - 60, now])
    }

    /// The main actor is this test, so the core cannot store the block while the test waits for it.
    @MainActor
    func testAnAnswerThatComesTooLateIsNotGivenOut() async throws {
        XCTAssertTrue(begin(1))
        XCTAssertEqual(give(1, 1, try record(saying: now - 60)), .record)
        XCTAssertEqual(give(1, 1, end(trim: 42)), .end)
        XCTAssertEqual(ShadowSession.syncAnswer(1, block: 1, timeout: 0.05).heldBecause, .tooLate)
        XCTAssertEqual(give(1, 2, end(trim: 43)), .end)
        let next = await answer(1, 2)
        XCTAssertNotNil(next.endData, "the first block is stored by now, so the second may free both")
        let again = await answer(1, 1)
        XCTAssertNil(again.endData)
        let stored = try await heartRates()
        XCTAssertEqual(stored, [now - 60])
    }

    func testOnlyAnAppBuiltForTheseCallsAndWithAnArchiveCanUseThem() async throws {
        XCTAssertEqual(open(calls: ShadowSession.strapCalls + 1), -4)
        try await Self.closeSession(at: storePath)
        XCTAssertEqual(ShadowSession.start(path: storePath, deviceId: "mg"), 0)
        XCTAssertFalse(begin(1), "without an archive a frame that becomes no row would be nowhere")
        XCTAssertEqual(open(), -6)
    }

    /// Android hands over what the strap sent, with the word about contact, and leaves the rest to the core.
    func testLiveReadingsFromATableAreNoHeartRateAndTheSameReadingsTwiceAreStoredOnce() async throws {
        func store(_ seconds: Range<Int>, _ contact: String, connected: Bool = false) async throws -> [String: Any] {
            let readings = seconds.map { second -> [String: Any] in
                ["recvMs": (now + second) * 1000 + 250, "bpm": 64, "rr": [900, 940], "contact": contact]
            }
            let asked: [String: Any] = ["deviceId": "mg", "family": "whoop5", "connected": connected, "readings": readings]
            let json = String(decoding: try JSONSerialization.data(withJSONObject: asked), as: UTF8.self)
            let answer = await CoreCall.run("live.storeReadings", json)
            return try XCTUnwrap(JSONSerialization.jsonObject(with: Data(answer.utf8)) as? [String: Any])
        }
        let worn = try await store(-30 ..< -20, "supported_detected", connected: true)
        XCTAssertEqual(worn["newRows"] as? [String: Int], ["hr": 10, "rr": 20, "events": 1])
        let table = try await store(-20 ..< -5, "supported_not_detected")
        XCTAssertEqual(table["readRows"] as? [String: Int], ["events": 1])
        let still = try await store(-5 ..< 0, "supported_not_detected")
        XCTAssertEqual(still["readRows"] as? [String: Int], [:], "nothing about contact has changed")
        let again = try await store(-30 ..< -20, "supported_detected", connected: true)
        XCTAssertEqual(again["newRows"] as? [String: Int], [:])
        let rows = try await heartRates()
        XCTAssertEqual(rows, Array((now - 30)..<(now - 20)))
        let contacts = try await ShadowSession.storeAndPath?.store.standardHRContacts(deviceId: "mg", from: 0, to: Int.max, limit: 10)
        XCTAssertEqual(contacts?.map(\.ts), [now - 30, now - 20])

        // The next sync puts it into the strap log.
        XCTAssertTrue(begin(1))
        XCTAssertEqual(give(1, 1, try record(saying: now - 60)), .record)
        XCTAssertEqual(give(1, 1, end(trim: 42)), .end)
        let block = await answer(1, 1)
        XCTAssertEqual(block.log.filter { $0.hasPrefix("Skin: ") },
                       [#"Skin: in the last day the strap said "skin" 1x, "no skin" 1x, "cannot tell" 0x"#])

        let unknown = await CoreCall.run("live.storeReadings",
                                         #"{"deviceId":"mg","readings":[{"recvMs":1000,"bpm":64,"rr":[],"contact":"maybe"}]}"#)
        XCTAssertEqual(unknown, #"{"error":"invalidRequest"}"#)
    }

    /// The strap's own live frames carry a heart rate and no word about contact. The session goes by what the readings
    /// said that Android handed over last, and a frame that the session did not take brings that word with it.
    func testLiveFramesFromATableAreNoHeartRateEither() async throws {
        let live = "aa1800ff28020f3de10100003c0000000000000000000000b7e67942"
        func store(_ op: String, _ asked: [String: Any]) async throws -> [String: Any] {
            let json = String(decoding: try JSONSerialization.data(withJSONObject: asked), as: UTF8.self)
            let answer = await CoreCall.run(op, json)
            return try XCTUnwrap(JSONSerialization.jsonObject(with: Data(answer.utf8)) as? [String: Any])
        }
        func frame(at second: Int, _ contact: String?) -> [String: Any] {
            var frame: [String: Any] = ["hex": live, "receivedAtSec": second]
            frame["contact"] = contact
            return ["deviceId": "mg", "family": "whoop4", "frames": [frame]]
        }
        _ = try await store("live.storeReadings", ["deviceId": "mg", "connected": true, "readings":
            [["recvMs": now * 1000, "bpm": 60, "rr": [], "contact": "supported_not_detected"] as [String: Any]]])
        XCTAssertTrue(ShadowSession.send(.live(try XCTUnwrap(RawHistoryArchive.frame(hex: live)), receivedAt: now)))
        XCTAssertTrue(ShadowSession.send(.flush))
        let settled = await Task.detached { ShadowSession.awaitQueuedEvents() }.value
        XCTAssertTrue(settled)
        let table = try await store("live.storeFrames", frame(at: now + 1, "supported_not_detected"))
        XCTAssertEqual(table["readRows"] as? [String: Int], [:])
        let none = try await heartRates()
        XCTAssertEqual(none, [])
        let believed = try await store("live.storeFrames", frame(at: now + 2, nil))
        XCTAssertEqual(believed["newRows"] as? [String: Int], ["hr": 1])
        let rows = try await heartRates()
        XCTAssertEqual(rows, [now + 2])
    }

    /// strap-96: frames that waited on the disk are asked for again in other groups. The strap's clock is two hours behind, and
    /// some frames take a little longer than others. A reading keeps its second, so nothing stands twice.
    func testALiveFrameHasOneTimeInWhateverCompanyItIsAskedFor() async throws {
        func live(_ strapSec: Int) -> String {
            let inner = [UInt8(40), 0] + le32(strapSec) + [0, 0, 62, 1, 0xE8, 3]
            let header: [UInt8] = [0xAA, 1, UInt8(inner.count + 4), 0, 1, 0]
            let crc = crc16Modbus(header)
            return (header + [UInt8(truncatingIfNeeded: crc), UInt8(crc >> 8)] + inner + le32(Int(crc32(inner)))).hexLower
        }
        func newRows(_ frames: ArraySlice<[String: Any]>) async throws -> [String: Int] {
            let json = String(decoding: try JSONSerialization.data(withJSONObject:
                ["deviceId": "mg", "family": "whoop5", "frames": Array(frames)] as [String: Any]), as: UTF8.self)
            let answer = await CoreCall.run("live.storeFrames", json)
            let stored = try XCTUnwrap(JSONSerialization.jsonObject(with: Data(answer.utf8)) as? [String: Any], answer)
            return try XCTUnwrap(stored["newRows"] as? [String: Int], answer)
        }
        let behind = 7_200
        // Once with what the strap answered about its clock, and once before it had answered, an hour earlier.
        for (start, isAnswered) in [(now - 600, true), (now - 3_600, false)] {
            let frames: [[String: Any]] = [0, 1, 0, 1, 1, 0].enumerated().map { at, late in
                var frame: [String: Any] = ["hex": live(start + at - behind), "receivedAtSec": start + at + late]
                if isAnswered { frame["clockBehindSec"] = behind }
                return frame
            }
            let first = try await newRows(frames[...])
            if isAnswered { XCTAssertEqual(first, ["hr": 6, "rr": 6]) }
            for group in [0..<1, 1..<3, 3..<6, 2..<5] {
                let again = try await newRows(frames[group])
                XCTAssertEqual(again, [:], "\(group), answered \(isAnswered)")
            }
            if isAnswered {
                let rows = try await heartRates()
                XCTAssertEqual(rows, (0..<6).map { start + $0 }, "a second apart, as the strap sent them")
            }
        }
    }

    /// Android stores no battery level that the strap says in an event: it hands the frame over, and the level gets the time
    /// in the frame, not the time it came.
    func testABatteryEventOfALiveFrameIsStoredWithTheStrapsOwnTime() async throws {
        var body = [UInt8](repeating: 0, count: 19)
        body.replaceSubrange(1..<5, with: le32(now - 120))
        body.replaceSubrange(10..<12, with: [UInt8(873 & 0xff), UInt8(873 >> 8)])
        body.replaceSubrange(14..<16, with: [UInt8(4012 & 0xff), UInt8(4012 >> 8)])
        body[18] = 1
        let inner = [UInt8(48), 0, 3] + body
        let header: [UInt8] = [0xAA, 1, UInt8(inner.count + 4), 0, 1, 0]
        let crc = crc16Modbus(header)
        let frame = header + [UInt8(truncatingIfNeeded: crc), UInt8(crc >> 8)] + inner + le32(Int(crc32(inner)))
        let asked: [String: Any] = ["deviceId": "mg", "family": "whoop5",
                                    "frames": [["hex": frame.hexLower, "receivedAtSec": now] as [String: Any]]]
        let json = String(decoding: try JSONSerialization.data(withJSONObject: asked), as: UTF8.self)
        for new in [["battery": 1, "events": 1], [:]] {
            let answer = await CoreCall.run("live.storeFrames", json)
            let stored = try XCTUnwrap(JSONSerialization.jsonObject(with: Data(answer.utf8)) as? [String: Any], answer)
            XCTAssertEqual(stored["newRows"] as? [String: Int], new, "asked for twice it is stored once")
        }
        let store = try XCTUnwrap(ShadowSession.storeAndPath?.store)
        let rows = try await store.batteryReadings(deviceId: "mg", from: 0, to: Int.max, limit: 10)
        XCTAssertEqual(rows.map(\.ts), [now - 120])
        XCTAssertEqual(rows.map(\.soc), [87.3])
        XCTAssertEqual(rows.map(\.mv), [4012])
        XCTAssertEqual(rows.map(\.charging), [true])
        XCTAssertEqual(rows.map(\.source), [BatterySample.sourceEvent])
    }

    /// Android's raw copy is worth something only when it can be read back, and more than once: into what a sync stored
    /// already, and into a store that has a hole in it.
    func testARawCopyIsReadBackByTheRulesOfASyncAndASecondRunStoresNothing() async throws {
        func ask(_ blocks: [[[UInt8]]]) async throws -> [String: Any] {
            let asked: [String: Any] = ["deviceId": "mg", "family": "whoop5", "blocks": blocks.map { frames -> [String: Any] in
                ["frames": frames.map(\.hexLower), "readAtSec": now]
            }]
            let json = String(decoding: try JSONSerialization.data(withJSONObject: asked), as: UTF8.self)
            let answer = await CoreCall.run("history.importFrames", json)
            return try XCTUnwrap(JSONSerialization.jsonObject(with: Data(answer.utf8)) as? [String: Any])
        }
        func inTheArchive() throws -> [[UInt8]] {
            let archive = archives.archive(for: "mg")
            return try (archive.unreadableFiles() + archive.undatedFiles()).flatMap { try RawHistoryArchive.records(in: $0) }
                .map(\.frame)
        }
        // The strap's own range says that it has nothing from 200 days ago. The copy does not know the range.
        let broken = try brokenRecord(), monthsOff = try record(saying: now - 200 * 86_400)
        let range = HistoryBasis(clock: nil, oldestUnix: now - 10 * 86_400, newestUnix: now, nowUnix: now)
        // Sync 1 carries a damaged frame (archived and held); Sync 2 replays intact frames so trim advances to 42.
        XCTAssertTrue(begin(1))
        for frame in [try record(saying: now - 60), broken, monthsOff] { _ = give(1, 1, frame) }
        XCTAssertEqual(ShadowSession.syncFrame(1, block: 1, frame: end(trim: 42), basis: range), .end)
        let held = await answer(1, 1)
        XCTAssertEqual(held.heldBecause, .frameBroken)
        XCTAssertEqual(held.found.leftOut.counts, ["failedCheck": 1, "impossibleDate": 1])
        _ = await finish(1)

        XCTAssertTrue(begin(2))
        for frame in [try record(saying: now - 60), try record(saying: now - 30), monthsOff] { _ = give(2, 1, frame) }
        XCTAssertEqual(ShadowSession.syncFrame(2, block: 1, frame: end(trim: 42), basis: range), .end)
        let synced = await answer(2, 1)
        XCTAssertNotNil(synced.endData)
        XCTAssertEqual(synced.found.leftOut.counts, ["impossibleDate": 1])
        XCTAssertEqual(try inTheArchive(), [broken, monthsOff])

        // The second block never reached the store. It has a broken frame of its own, so the first one is not the last
        // in the archive any more.
        var broken2 = broken
        broken2[41] ^= 0xFF
        let copy = [[try record(saying: now - 60), broken, monthsOff], [try record(saying: now - 50), broken2]]
        let first = try await ask(copy)
        XCTAssertEqual(first["blocks"] as? Int, 2)
        XCTAssertEqual(first["frames"] as? Int, 5)
        XCTAssertEqual(first["inArchive"] as? Int, 2)
        XCTAssertEqual((first["readRows"] as? [String: Int])?["hr"], 2)
        XCTAssertEqual((first["newRows"] as? [String: Int])?["hr"], 1)
        XCTAssertNil(first["stopped"])
        let rows = try await heartRates()
        XCTAssertEqual(rows, [now - 60, now - 50, now - 30], "and none from 200 days ago")
        XCTAssertEqual(try inTheArchive(), [broken, broken2, monthsOff])

        for _ in 0..<2 {
            let again = try await ask(copy)
            XCTAssertEqual(again["newRows"] as? [String: Int], [:])
            XCTAssertEqual(again["inArchive"] as? Int, 3)
            XCTAssertEqual(try inTheArchive(), [broken, broken2, monthsOff])
        }
        let cursor = try await ShadowSession.storeAndPath?.store.cursor(WhoopStore.strapTrimCursor)
        XCTAssertEqual(cursor, 42, "nothing more was said about how far the strap got")
        let holed = await CoreCall.run("history.importFrames",
                                       #"{"deviceId":"mg","family":"whoop5","blocks":[{"frames":["a"],"readAtSec":1}]}"#)
        XCTAssertEqual(holed, #"{"error":"invalidRequest","field":"frames"}"#)
    }

    /// They are on the disk before the bytes come, and Android has nothing to keep for itself.
    func testHighRateRecordsOfASyncAreKeptApart() async throws {
        let light = puffinCommandFrame(cmd: 0x80, seq: 20, payload: [0, 0, 0, 0] + le32(now - 60) + [UInt8](repeating: 9, count: 60), type: 47)
        XCTAssertTrue(begin(1))
        XCTAssertEqual(give(1, 1, try record(saying: now - 60)), .record)
        XCTAssertEqual(give(1, 1, light), .record)
        XCTAssertEqual(give(1, 1, end(trim: 42, frames: 2), kept: 0), .end)
        let block = await answer(1, 1)
        XCTAssertNotNil(block.endData)
        XCTAssertEqual(block.found.highRate, 1)
        let kept = try archives.archive(for: "mg").highRateFiles().flatMap { try RawHistoryArchive.records(in: $0) }
        XCTAssertEqual(kept.map(\.frame), [light])
        let all = await finish(1)
        XCTAssertEqual(all?.highRate, 1)
        XCTAssertTrue(all?.log.contains { $0.contains("1 high-rate record(s)") } ?? false)
    }

    /// A copy with high-rate records gives back the others. Nobody lets go of a copy because it was read.
    func testHighRateRecordsInACopyAreCountedAndTheOthersAreStored() async throws {
        let highRate = puffinCommandFrame(cmd: 0x80, seq: 20, payload: [0, 0, 0, 0] + le32(now - 60)
                                          + [UInt8](repeating: 9, count: 60), type: 47)
        let frames = [highRate, try record(saying: now - 60)].map(\.hexLower)
        let asked: [String: Any] = ["deviceId": "mg", "family": "whoop5",
                                    "blocks": [["frames": frames, "readAtSec": now] as [String: Any]]]
        let json = String(decoding: try JSONSerialization.data(withJSONObject: asked), as: UTF8.self)
        let answer = await CoreCall.run("history.importFrames", json)
        let read = try XCTUnwrap(JSONSerialization.jsonObject(with: Data(answer.utf8)) as? [String: Any])
        XCTAssertEqual(read["highRate"] as? Int, 1)
        XCTAssertEqual((read["newRows"] as? [String: Int])?["hr"], 1)
        XCTAssertEqual(archives.archive(for: "mg").readAll().count, 0)
    }

    /// R1 counterexamples through the JNI bridge (`ShadowSession.syncBegin/syncFrame/syncAnswer/syncEnd`)
    /// for BOTH WHOOP 4 and WHOOP 5/MG: 4+1 live event holds with 0 ACK, repeated loss holds, changed END holds,
    /// later clean END holds, and only verified complete 5-record replay clears the persisted hold and emits exact ACK.
    func testR1CounterexamplesAcrossWhoop4AndWhoop5BridgeSessions() async throws {
        func whoop4Record(saying unix: Int) -> [UInt8] {
            var payload = [UInt8](repeating: 0, count: 73)
            payload.replaceSubrange(4..<8, with: le32(unix))
            payload[71] = 64
            return frameFromPayload(payload, type: 47, seq: 25)
        }
        func makeRecord(saying unix: Int, whoop5: Bool) throws -> [UInt8] {
            whoop5 ? try record(saying: unix) : whoop4Record(saying: unix)
        }
        func makeEvent(saying unix: Int, whoop5: Bool) -> [UInt8] {
            whoop5 ? wristOff(saying: unix) : frameFromPayload([0] + le32(unix), type: 48, seq: 1, cmd: 10)
        }
        func makeStart(whoop5: Bool) -> [UInt8] {
            whoop5 ? framed([UInt8(49), 0, 1, 0]) : frameFromPayload([], type: 49, seq: 0, cmd: 1)
        }
        func makeEnd(trim: Int, frames: Int, unix: Int, whoop5: Bool) -> [UInt8] {
            whoop5
                ? framed([UInt8(49), 0, 2] + le32(unix) + [0, 0] + le32(frames) + le32(trim) + [1, 2, 3, 4])
                : frameFromPayload(le32(unix) + [0, 0] + le32(frames) + le32(trim) + [1, 2, 3, 4], type: 49, seq: 0, cmd: 2)
        }

        var syncId: Int64 = 100
        for whoop5 in [false, true] {
            let label = whoop5 ? "whoop5" : "whoop4"
            let base = now - (whoop5 ? 600 : 1_200)
            let endTrim = whoop5 ? 72 : 62
            let endFrame = makeEnd(trim: endTrim, frames: 5, unix: base + 10, whoop5: whoop5)

            func runAttempt(_ body: [[UInt8]], closing: [UInt8]) async -> HistoryBlockAnswer {
                syncId += 1
                let id = syncId
                XCTAssertTrue(ShadowSession.syncBegin(id, whoop5: whoop5, continued: false, offWrist: false), label)
                XCTAssertEqual(give(id, 1, makeStart(whoop5: whoop5), kept: 0), .start, label)
                for f in body { XCTAssertEqual(give(id, 1, f, kept: 0), .record, label) }
                XCTAssertEqual(give(id, 1, closing, kept: 0), .end, label)
                let ans = await answer(id, 1)
                _ = await finish(id)
                return ans
            }

            let fourPlusEvent = try (0..<4).map { try makeRecord(saying: base + $0, whoop5: whoop5) }
                + [makeEvent(saying: base + 4, whoop5: whoop5)]

            // 1. 4 intact historical records + 1 live type-48 event 1s newer (zero stray, zero corrupt) -> HELD, 0 ACK.
            let first = await runAttempt(fourPlusEvent, closing: endFrame)
            XCTAssertEqual(first.heldBecause, .frameMissed, "\(label): 4+1 live event must hold")
            XCTAssertNil(first.endData, "\(label): 0 ACK on 4+1")

            // 2. Repeated incomplete 4+1 loss -> HELD, 0 ACK.
            let repeated = await runAttempt(fourPlusEvent, closing: endFrame)
            XCTAssertEqual(repeated.heldBecause, .frameMissed, "\(label): repeated 4+1 must hold")
            XCTAssertNil(repeated.endData, "\(label): 0 ACK on repeated 4+1")

            // 3. Changed END (same trim token, weakened count=4 or changed unix) -> HELD, 0 ACK.
            let fourOnly = try (0..<4).map { try makeRecord(saying: base + $0, whoop5: whoop5) }
            let changedCount = await runAttempt(fourOnly, closing: makeEnd(trim: endTrim, frames: 4, unix: base + 10, whoop5: whoop5))
            XCTAssertEqual(changedCount.heldBecause, .frameMissed, "\(label): changed declared count must hold")
            XCTAssertNil(changedCount.endData)
            let changedUnix = await runAttempt(fourOnly, closing: makeEnd(trim: endTrim, frames: 5, unix: base + 70, whoop5: whoop5))
            XCTAssertEqual(changedUnix.heldBecause, .frameMissed, "\(label): changed unix must hold")
            XCTAssertNil(changedUnix.endData)

            // 4. Later clean END (different trim token + 5 disjoint clean records) -> HELD, 0 ACK.
            let laterFive = try (20..<25).map { try makeRecord(saying: base + $0, whoop5: whoop5) }
            let laterClean = await runAttempt(laterFive, closing: makeEnd(trim: endTrim + 1, frames: 5, unix: base + 40, whoop5: whoop5))
            XCTAssertEqual(laterClean.heldBecause, .frameMissed, "\(label): later clean END must not clear prior hold")
            XCTAssertNil(laterClean.endData)

            // 5. Verified complete replay of all 5 historical records -> clears hold and emits exact END token.
            let completeFive = try (0..<5).map { try makeRecord(saying: base + $0, whoop5: whoop5) }
            let complete = await runAttempt(completeFive, closing: endFrame)
            XCTAssertNil(complete.heldBecause, "\(label): complete 5-record replay must pass")
            XCTAssertEqual(complete.endData, (le32(endTrim) + [1, 2, 3, 4]).hexLower, "\(label): exact ACK token")
        }
    }

    /// Build 9 origin provenance end-to-end through `ShadowSession.syncFrame(..., origin:)` across BOTH
    /// WHOOP 4 and WHOOP 5/MG:
    ///  - 85 non-events (30 records + 55 console) + 3 historical type-48 events with `.unknown` seeds persisted hold.
    ///  - Replaying the exact 85 + 3 block on `.dataChannel` with refreshed `endUnix` clears the persisted hold and emits ACK.
    ///  - Interleaved live `.eventChannel` event on a complete 85 + 3 block passes with 0 false excess.
    ///  - Deficit block + `.eventChannel` / `.unknown` / fresh `.dataChannel` / cross-channel duplicate holds with 0 ACKs.
    func testBuild9OriginProvenanceAcrossWhoop4AndWhoop5BridgeSessions() async throws {
        func whoop4Record(saying unix: Int) -> [UInt8] {
            var payload = [UInt8](repeating: 0, count: 73)
            payload.replaceSubrange(4..<8, with: le32(unix))
            payload[71] = 64
            return frameFromPayload(payload, type: 47, seq: 25)
        }
        func makeRecord(saying unix: Int, whoop5: Bool) throws -> [UInt8] {
            whoop5 ? try record(saying: unix) : whoop4Record(saying: unix)
        }
        func makeConsole(_ index: Int, unix: Int, whoop5: Bool) -> [UInt8] {
            whoop5
                ? framed([UInt8(50), UInt8(index & 0xFF), 2, 0] + le32(unix) + [0, 0, 4, 0, 1, 0x6F, 0x6B, UInt8(index & 0xFF), 0x0A])
                : frameFromPayload(le32(unix) + [UInt8(index & 0xFF), 0x6F, 0x6B], type: 50, seq: UInt8(index & 0xFF), cmd: 0)
        }
        func makeEvent(kind: UInt8, seq: UInt8, unix: Int, whoop5: Bool) -> [UInt8] {
            whoop5
                ? framed([UInt8(48), seq, kind, 0] + le32(unix) + [0, 0, 0, 0])
                : frameFromPayload([0] + le32(unix), type: 48, seq: seq, cmd: kind)
        }
        func makeStart(whoop5: Bool) -> [UInt8] {
            whoop5 ? framed([UInt8(49), 0, 1, 0]) : frameFromPayload([], type: 49, seq: 0, cmd: 1)
        }
        func makeEnd(trim: Int, frames: Int, unix: Int, whoop5: Bool) -> [UInt8] {
            whoop5
                ? framed([UInt8(49), 0, 2] + le32(unix) + [0, 0] + le32(frames) + le32(trim) + [1, 2, 3, 4])
                : frameFromPayload(le32(unix) + [0, 0] + le32(frames) + le32(trim) + [1, 2, 3, 4], type: 49, seq: 0, cmd: 2)
        }

        var syncId: Int64 = 200
        for whoop5 in [false, true] {
            let label = whoop5 ? "whoop5" : "whoop4"
            let base = now - (whoop5 ? 3_600 : 7_200)
            let trim1 = whoop5 ? 201 : 101
            let trim2 = trim1 + 1
            let trim3 = trim1 + 2

            func runAttempt(_ frames: [([UInt8], StrapFrameOrigin)], closing: [UInt8]) async -> HistoryBlockAnswer {
                syncId += 1
                let id = syncId
                XCTAssertTrue(ShadowSession.syncBegin(id, whoop5: whoop5, continued: false, offWrist: false), label)
                XCTAssertEqual(give(id, 1, makeStart(whoop5: whoop5), kept: 0, origin: .dataChannel), .start, label)
                for (f, orig) in frames {
                    XCTAssertEqual(give(id, 1, f, kept: 0, origin: orig), .record, label)
                }
                XCTAssertEqual(give(id, 1, closing, kept: 0, origin: .dataChannel), .end, label)
                let ans = await answer(id, 1)
                _ = await finish(id)
                return ans
            }

            let recs1 = try (0..<30).map { try makeRecord(saying: base + $0, whoop5: whoop5) }
            let cons1 = (0..<55).map { makeConsole($0, unix: base + $0, whoop5: whoop5) }
            let evs1 = [
                makeEvent(kind: 123, seq: 1, unix: base + 5, whoop5: whoop5),
                makeEvent(kind: 3, seq: 2, unix: base + 12, whoop5: whoop5),
                makeEvent(kind: 63, seq: 3, unix: base + 29, whoop5: whoop5),
            ]
            let all88 = recs1 + cons1 + evs1

            // 1. Seed persisted hold via `.unknown` origin at endUnix = T1.
            let seeded = await runAttempt(all88.map { ($0, .unknown) },
                                          closing: makeEnd(trim: trim1, frames: 88, unix: base + 600, whoop5: whoop5))
            XCTAssertEqual(seeded.heldBecause, .frameMissed, "\(label): .unknown origin must hold 85+3")
            XCTAssertNil(seeded.endData)

            // 2. Replay exact 85 + 3 block on `.dataChannel` with refreshed endUnix = T2 != T1 -> clears hold & emits ACK.
            let cleared = await runAttempt(all88.map { ($0, .dataChannel) },
                                           closing: makeEnd(trim: trim1, frames: 88, unix: base + 720, whoop5: whoop5))
            XCTAssertNil(cleared.heldBecause, "\(label): DATA_05 85+3 with refreshed endUnix must clear hold")
            XCTAssertEqual(cleared.endData, (le32(trim1) + [1, 2, 3, 4]).hexLower)

            // 3. Next block with complete 85 + 3 on `.dataChannel` PLUS live `.eventChannel` double-tap -> PASSES.
            let recs2 = try (40..<70).map { try makeRecord(saying: base + $0, whoop5: whoop5) }
            let cons2 = (55..<110).map { makeConsole($0, unix: base + 40 + ($0 - 55), whoop5: whoop5) }
            let evs2 = [
                makeEvent(kind: 123, seq: 11, unix: base + 45, whoop5: whoop5),
                makeEvent(kind: 3, seq: 12, unix: base + 52, whoop5: whoop5),
                makeEvent(kind: 63, seq: 13, unix: base + 69, whoop5: whoop5),
            ]
            let liveTap = makeEvent(kind: 14, seq: 99, unix: base + 750, whoop5: whoop5)
            let withLive = (recs2 + cons2 + evs2).map { ($0, StrapFrameOrigin.dataChannel) } + [(liveTap, .eventChannel)]
            let passedNext = await runAttempt(withLive,
                                              closing: makeEnd(trim: trim2, frames: 88, unix: base + 780, whoop5: whoop5))
            XCTAssertNil(passedNext.heldBecause, "\(label): interleaved EVENT_04 double-tap must not cause excess")
            XCTAssertEqual(passedNext.endData, (le32(trim2) + [1, 2, 3, 4]).hexLower)

            // 4. Deficit controls: `.eventChannel`, `.unknown`, `.commandChannel`, and `.auxChannel` -> HOLD, 0 ACK.
            // Proven `DATA_05` fresh event and mirrored `DATA_05`+`EVENT_04` event credit `1:1` and PASS (Fix 2).
            let fourRecs = try (100..<104).map { try makeRecord(saying: base + $0, whoop5: whoop5) }
            let oldEv = makeEvent(kind: 3, seq: 31, unix: base + 102, whoop5: whoop5)
            let oldEvDup = makeEvent(kind: 3, seq: 32, unix: base + 102, whoop5: whoop5)
            let freshEv = makeEvent(kind: 14, seq: 33, unix: base + 104, whoop5: whoop5)
            let end3 = makeEnd(trim: trim3, frames: 5, unix: base + 105, whoop5: whoop5)

            let ev04Deficit = await runAttempt(fourRecs.map { ($0, .dataChannel) } + [(oldEv, .eventChannel)], closing: end3)
            XCTAssertEqual(ev04Deficit.heldBecause, .frameMissed, "\(label): EVENT_04 must not fill deficit")
            XCTAssertNil(ev04Deficit.endData)

            let unknownDeficit = await runAttempt(fourRecs.map { ($0, .dataChannel) } + [(oldEv, .unknown)], closing: end3)
            XCTAssertEqual(unknownDeficit.heldBecause, .frameMissed, "\(label): .unknown must not fill deficit")
            XCTAssertNil(unknownDeficit.endData)

            let cmdDeficit = await runAttempt(fourRecs.map { ($0, .dataChannel) } + [(oldEv, .commandChannel)], closing: end3)
            XCTAssertEqual(cmdDeficit.heldBecause, .frameMissed, "\(label): .commandChannel must not fill deficit")
            XCTAssertNil(cmdDeficit.endData)

            // Clean up hold on trim3 via verified 4 records + fresh DATA_05 event (credits 1:1 on DATA_05).
            let freshDataPass = await runAttempt(fourRecs.map { ($0, .dataChannel) } + [(freshEv, .dataChannel)],
                                                 closing: makeEnd(trim: trim3, frames: 5, unix: base + 900, whoop5: whoop5))
            XCTAssertNil(freshDataPass.heldBecause, "\(label): intact fresh DATA_05 event must credit 1:1")
            XCTAssertEqual(freshDataPass.endData, (le32(trim3) + [1, 2, 3, 4]).hexLower)

            // Mirrored EVENT_04 + DATA_05 event on next block credits DATA_05 copy once without false excess.
            let trim4 = trim3 + 1
            let mirroredRecs = try (110..<114).map { try makeRecord(saying: base + $0, whoop5: whoop5) }
            let dupPass = await runAttempt(mirroredRecs.map { ($0, .dataChannel) } + [(oldEv, .eventChannel), (oldEvDup, .dataChannel)],
                                           closing: makeEnd(trim: trim4, frames: 5, unix: base + 960, whoop5: whoop5))
            XCTAssertNil(dupPass.heldBecause, "\(label): mirrored DATA_05+EVENT_04 event must credit DATA_05 once")
            XCTAssertEqual(dupPass.endData, (le32(trim4) + [1, 2, 3, 4]).hexLower)
        }
    }

    /// Build 10 Block 56 bridge regression through `ShadowSession.syncFrame(..., origin:)`:
    ///  - `9` type-47 + `8` historical DATA_05 type-48 + `33` type-50 + `2` unfamiliar-routing CRC-valid type-54
    ///    across a persisted hold + refreshed `endUnix` returns `.record` (`FrameKind.record`) for admitted wrappers,
    ///    clears the persisted hold, archives exact wrapper bytes, and emits exact ACK.
    ///  - Type `53` and `55` unfamiliar-routing wrappers on `.dataChannel` also return `.record` and drain cleanly.
    ///  - CRC-corrupt type-54 and `.unknown`/`.eventChannel`-origin unfamiliar-routing type-54 still return `.broken`
    ///    and hold with `0` ACKs.
    func testBuild10PuffinWrappersAcrossShadowSessionBridgeWithNegativeControls() async throws {
        func framedWithRouting(_ inner: [UInt8], routing: UInt16) -> [UInt8] {
            let declLen = inner.count + 4
            let header: [UInt8] = [
                0xAA, 0x01,
                UInt8(declLen & 0xFF), UInt8((declLen >> 8) & 0xFF),
                UInt8(routing & 0xFF), UInt8((routing >> 8) & 0xFF),
            ]
            let crc16 = crc16Modbus(header)
            return header + [UInt8(crc16 & 0xFF), UInt8((crc16 >> 8) & 0xFF)] + inner + le32(Int(crc32(inner)))
        }
        func makeConsole(_ index: Int, unix: Int) -> [UInt8] {
            framed([UInt8(50), UInt8(index & 0xFF), 2, 0] + le32(unix) + [0, 0, 4, 0, 1, 0x6F, 0x6B, UInt8(index & 0xFF), 0x0A])
        }
        func makeEvent(kind: UInt8, seq: UInt8, unix: Int) -> [UInt8] {
            framed([UInt8(48), seq, kind, 0] + le32(unix) + [0, 0, 0, 0])
        }
        func makePuffinWrapper(type: UInt8, seq: UInt8, routing: UInt16, tag: UInt8) -> [UInt8] {
            framedWithRouting([type, seq, 0x00, tag, 0x11, 0x22, 0x33, 0x44], routing: routing)
        }
        func makeEnd(trim: Int, frames: Int, unix: Int) -> [UInt8] {
            framed([UInt8(49), 0, 2] + le32(unix) + [0, 0] + le32(frames) + le32(trim) + [1, 2, 3, 4])
        }

        let base = now - 3_600
        let startFrame = framed([UInt8(49), 0, 1, 0])
        let recs56 = try (0..<9).map { try record(saying: base + $0) }
        let evs56 = (0..<8).map { makeEvent(kind: 63, seq: UInt8($0 + 1), unix: base + $0) }
        let cons56 = (0..<33).map { makeConsole($0, unix: base + $0) }
        let type54A = makePuffinWrapper(type: 54, seq: 1, routing: 0x0102, tag: 0xA1)
        let type54B = makePuffinWrapper(type: 54, seq: 2, routing: 0x0405, tag: 0xB2)

        // 1. Seed persisted hold with unfamiliar-routing type-54 on `.unknown` -> returns `.broken` and holds with 0 ACK.
        XCTAssertTrue(begin(301))
        XCTAssertEqual(give(301, 1, startFrame, kept: 0, origin: .dataChannel), .start)
        for f in recs56 + evs56 + cons56 {
            XCTAssertEqual(give(301, 1, f, kept: 0, origin: .dataChannel), .record)
        }
        XCTAssertEqual(give(301, 1, type54A, kept: 0, origin: .unknown), .broken)
        XCTAssertEqual(give(301, 1, type54B, kept: 0, origin: .unknown), .broken)
        XCTAssertEqual(give(301, 1, makeEnd(trim: 560, frames: 52, unix: base + 600), kept: 0, origin: .dataChannel), .end)
        let seeded = await answer(301, 1)
        XCTAssertEqual(seeded.heldBecause, .frameMissed)
        XCTAssertNil(seeded.endData)
        _ = await finish(301)

        // 2. Replay Block 56 mix on `.dataChannel` with refreshed endUnix -> returns `.record`, clears hold, emits exact ACK.
        XCTAssertTrue(begin(302))
        XCTAssertEqual(give(302, 1, startFrame, kept: 0, origin: .dataChannel), .start)
        for f in recs56 + evs56 + cons56 {
            XCTAssertEqual(give(302, 1, f, kept: 0, origin: .dataChannel), .record)
        }
        XCTAssertEqual(give(302, 1, type54A, kept: 0, origin: .dataChannel), .record)
        XCTAssertEqual(give(302, 1, type54B, kept: 0, origin: .dataChannel), .record)
        XCTAssertEqual(give(302, 1, makeEnd(trim: 560, frames: 52, unix: base + 720), kept: 0, origin: .dataChannel), .end)
        let cleared = await answer(302, 1)
        XCTAssertNil(cleared.heldBecause)
        XCTAssertEqual(cleared.found.frames, 52)
        XCTAssertEqual(cleared.found.leftOut.count(.failedCheck), 0)
        XCTAssertEqual(cleared.found.leftOut.count(.unknownType), 2)
        XCTAssertEqual(cleared.endData, (le32(560) + [1, 2, 3, 4]).hexLower)

        // Block 57 with type 53 and type 55 wrappers on `.dataChannel` passes in the same sync.
        let type53 = makePuffinWrapper(type: 53, seq: 3, routing: 0x0203, tag: 0x53)
        let type55 = makePuffinWrapper(type: 55, seq: 4, routing: 0x0506, tag: 0x55)
        XCTAssertEqual(give(302, 2, startFrame, kept: 0, origin: .dataChannel), .start)
        for f in try (20..<23).map({ try record(saying: base + $0) }) {
            XCTAssertEqual(give(302, 2, f, kept: 0, origin: .dataChannel), .record)
        }
        XCTAssertEqual(give(302, 2, type53, kept: 0, origin: .dataChannel), .record)
        XCTAssertEqual(give(302, 2, type55, kept: 0, origin: .dataChannel), .record)
        XCTAssertEqual(give(302, 2, makeEnd(trim: 561, frames: 5, unix: base + 780), kept: 0, origin: .dataChannel), .end)
        let block57 = await answer(302, 2)
        XCTAssertNil(block57.heldBecause)
        XCTAssertEqual(block57.endData, (le32(561) + [1, 2, 3, 4]).hexLower)
        _ = await finish(302)

        let archived = try archives.archive(for: "mg").unreadableFiles()
            .flatMap { try RawHistoryArchive.records(in: $0) }
            .map(\.frame)
        XCTAssertTrue(archived.contains(type54A))
        XCTAssertTrue(archived.contains(type54B))
        XCTAssertTrue(archived.contains(type53))
        XCTAssertTrue(archived.contains(type55))

        // 3. Negative controls: CRC-corrupt type-54 on `.dataChannel` and non-DATA_05 unfamiliar-routing type-54 -> `.broken`, 0 ACKs.
        var badCrc32 = type54A
        badCrc32[badCrc32.count - 1] ^= 0xFF
        var badCrc16 = type54B
        badCrc16[6] ^= 0xFF

        let negativeCases: [([UInt8], StrapFrameOrigin, Int64, Int)] = [
            (badCrc32, .dataChannel, 303, 562),
            (badCrc16, .dataChannel, 304, 563),
            (type54A, .unknown, 305, 564),
            (type54A, .eventChannel, 306, 565),
        ]
        for (badFrame, origin, syncId, trimVal) in negativeCases {
            XCTAssertTrue(begin(syncId))
            XCTAssertEqual(give(syncId, 1, startFrame, kept: 0, origin: .dataChannel), .start)
            for f in try (40..<44).map({ try record(saying: base + $0) }) {
                XCTAssertEqual(give(syncId, 1, f, kept: 0, origin: .dataChannel), .record)
            }
            XCTAssertEqual(give(syncId, 1, badFrame, kept: 0, origin: origin), .broken)
            XCTAssertEqual(give(syncId, 1, makeEnd(trim: trimVal, frames: 5, unix: base + 840), kept: 0, origin: .dataChannel), .end)
            let negAns = await answer(syncId, 1)
            XCTAssertNotNil(negAns.heldBecause)
            XCTAssertNil(negAns.endData)
            _ = await finish(syncId)
        }

        // 4. V3 bridge verification (Blockers 1, 6, 9):
        //    - Unfamiliar-routing type 56 (PUFFIN_METADATA) returns `.broken`.
        //    - Strict-routing WHOOP 5 type-56 HISTORY_END + type-56 HISTORY_COMPLETE passes Block 56 cleanly.
        //    - Blocker 9: HistoryBlockAnswer JSON encodes explicit `"stopSync":true` on BOTH repeated same-block
        //      hold AND disjoint unresolved hold (and `"stopSync":false` on clean pass / first hold).
        //    - Blocker 6: ShadowSession.setExternalRange clears persisted hold on genuine external trim, keeps
        //      wrap counterexample held, clears on readPointer < 0, and fails closed on invalid bounds / sync.
        let type60 = makePuffinWrapper(type: 60, seq: 9, routing: 0x0708, tag: 0x60)
        let badMeta56 = framedWithRouting([56, 0, 2] + le32(base + 900) + [0, 0] + le32(5) + le32(700) + [1, 2, 3, 4],
                                          routing: 0x0102)
        XCTAssertTrue(begin(307))
        XCTAssertEqual(give(307, 1, startFrame, kept: 0, origin: .dataChannel), .start)
        XCTAssertEqual(give(307, 1, badMeta56, kept: 0, origin: .dataChannel), .broken)
        _ = await finish(307)

        // Blocker 9: disjoint unresolved hold (held=562 from negativeCases above, incoming=701 without range)
        // encodes explicit `"stopSync":true` in HistoryBlockAnswer JSON!
        XCTAssertTrue(begin(308))
        XCTAssertEqual(give(308, 1, startFrame, kept: 0, origin: .dataChannel), .start)
        for f in try (60..<64).map({ try record(saying: base + $0) }) {
            XCTAssertEqual(give(308, 1, f, kept: 0, origin: .dataChannel), .record)
        }
        XCTAssertEqual(give(308, 1, type60, kept: 0, origin: .dataChannel), .record)
        XCTAssertEqual(give(308, 1, makeEnd(trim: 701, frames: 5, unix: base + 915), kept: 0, origin: .dataChannel), .end)
        let disjointHeld = await answer(308, 1)
        XCTAssertEqual(disjointHeld.heldBecause, .frameMissed)
        XCTAssertTrue(disjointHeld.stopSync)
        let disjointJson = CoreRead.json(disjointHeld)
        XCTAssertTrue(disjointJson.contains("\"stopSync\":true"), "disjoint hold JSON must include stopSync:true: \(disjointJson)")
        _ = await finish(308)

        // Blocker 6: ShadowSession.setExternalRange validation + genuine external trim clears persisted hold (562 -> 701).
        XCTAssertFalse(ShadowSession.setExternalRange(999, readPointer: 635, writePointer: 700, capacity: 1024))
        XCTAssertTrue(begin(309))
        XCTAssertFalse(ShadowSession.setExternalRange(309, readPointer: 1024, writePointer: 700, capacity: 1024))
        XCTAssertFalse(ShadowSession.setExternalRange(309, readPointer: 635, writePointer: 700, capacity: 0))
        XCTAssertTrue(ShadowSession.setExternalRange(309, readPointer: 635, writePointer: 750, capacity: 1024))
        XCTAssertEqual(give(309, 1, startFrame, kept: 0, origin: .dataChannel), .start)
        for f in try (60..<64).map({ try record(saying: base + $0) }) {
            XCTAssertEqual(give(309, 1, f, kept: 0, origin: .dataChannel), .record)
        }
        XCTAssertEqual(give(309, 1, type60, kept: 0, origin: .dataChannel), .record)
        XCTAssertEqual(give(309, 1, makeEnd(trim: 701, frames: 5, unix: base + 920), kept: 0, origin: .dataChannel), .end)
        let extCleared = await answer(309, 1)
        XCTAssertNil(extCleared.heldBecause, "ShadowSession.setExternalRange genuine external trim must clear persisted hold")
        XCTAssertFalse(extCleared.stopSync)
        XCTAssertTrue(CoreRead.json(extCleared).contains("\"stopSync\":false"))
        XCTAssertEqual(extCleared.endData, (le32(701) + [1, 2, 3, 4]).hexLower)

        // Clear external range with readPointer < 0, then verify recordless DATA_05 charging block drains cleanly.
        XCTAssertTrue(ShadowSession.setExternalRange(309, readPointer: -1, writePointer: -1, capacity: -1))
        XCTAssertEqual(give(309, 2, startFrame, kept: 0, origin: .dataChannel), .start)
        XCTAssertEqual(give(309, 2, makeEvent(kind: 10, seq: 1, unix: base + 930), kept: 0, origin: .dataChannel), .record)
        XCTAssertEqual(give(309, 2, makeEvent(kind: 7, seq: 2, unix: base + 5930), kept: 0, origin: .dataChannel), .record)
        XCTAssertEqual(give(309, 2, makeConsole(99, unix: base + 5935), kept: 0, origin: .dataChannel), .record)
        XCTAssertEqual(give(309, 2, makeEnd(trim: 702, frames: 3, unix: base + 5940), kept: 0, origin: .dataChannel), .end)
        let recordlessAns = await answer(309, 2)
        XCTAssertNil(recordlessAns.heldBecause, "recordless +5000s DATA_05 charging block must drain cleanly")
        XCTAssertEqual(recordlessAns.endData, (le32(702) + [1, 2, 3, 4]).hexLower)

        // Blocker 1: Block 56 (9/8/33/2 type-54) closed by strict-routing WHOOP 5 type-56 HISTORY_END + type-56 HISTORY_COMPLETE.
        let end56 = framedWithRouting([56, 0, 2] + le32(base + 5960) + [0, 0] + le32(52) + le32(703) + [1, 2, 3, 4],
                                      routing: 0x0001)
        let complete56 = framedWithRouting([56, 0, 3, 0], routing: 0x0001)
        XCTAssertEqual(give(309, 3, startFrame, kept: 0, origin: .dataChannel), .start)
        for f in recs56 + evs56 + cons56 + [type54A, type54B] {
            XCTAssertEqual(give(309, 3, f, kept: 0, origin: .dataChannel), .record)
        }
        XCTAssertEqual(give(309, 3, end56, kept: 0, origin: .dataChannel), .end)
        let ans56 = await answer(309, 3)
        XCTAssertNil(ans56.heldBecause, "strict-routing type-56 HISTORY_END must pass Block 56 through ShadowSession")
        XCTAssertEqual(ans56.endData, (le32(703) + [1, 2, 3, 4]).hexLower)
        XCTAssertEqual(give(309, 4, complete56, kept: 0, origin: .dataChannel), .complete)
        _ = await finish(309)

        // Blocker 6 + Blocker 9: Seed hold at trim=4, verify repeated same-block hold emits `"stopSync":true`,
        // then verify wrap counterexample (cap=1024, read=1000, write=20, held=4, END=8) STILL HOLDS through ShadowSession!
        XCTAssertTrue(begin(310))
        XCTAssertEqual(give(310, 1, startFrame, kept: 0, origin: .dataChannel), .start)
        for f in try (70..<74).map({ try record(saying: base + $0) }) {
            XCTAssertEqual(give(310, 1, f, kept: 0, origin: .dataChannel), .record)
        }
        XCTAssertEqual(give(310, 1, makeEnd(trim: 4, frames: 5, unix: base + 6000), kept: 0, origin: .dataChannel), .end)
        let firstHold4 = await answer(310, 1)
        XCTAssertEqual(firstHold4.heldBecause, .frameMissed)
        XCTAssertFalse(firstHold4.stopSync)
        _ = await finish(310)

        XCTAssertTrue(begin(311))
        XCTAssertEqual(give(311, 1, startFrame, kept: 0, origin: .dataChannel), .start)
        for f in try (70..<74).map({ try record(saying: base + $0) }) {
            XCTAssertEqual(give(311, 1, f, kept: 0, origin: .dataChannel), .record)
        }
        XCTAssertEqual(give(311, 1, makeEnd(trim: 4, frames: 5, unix: base + 6000), kept: 0, origin: .dataChannel), .end)
        let repeatedHold4 = await answer(311, 1)
        XCTAssertEqual(repeatedHold4.heldBecause, .frameMissed)
        XCTAssertTrue(repeatedHold4.stopSync)
        let repeatedJson = CoreRead.json(repeatedHold4)
        XCTAssertTrue(repeatedJson.contains("\"stopSync\":true"), "repeated same-block hold JSON must include stopSync:true: \(repeatedJson)")
        _ = await finish(311)

        XCTAssertTrue(begin(312))
        XCTAssertTrue(ShadowSession.setExternalRange(312, readPointer: 1000, writePointer: 20, capacity: 1024))
        XCTAssertEqual(give(312, 1, startFrame, kept: 0, origin: .dataChannel), .start)
        for f in try (80..<85).map({ try record(saying: base + $0) }) {
            XCTAssertEqual(give(312, 1, f, kept: 0, origin: .dataChannel), .record)
        }
        XCTAssertEqual(give(312, 1, makeEnd(trim: 8, frames: 5, unix: base + 6060), kept: 0, origin: .dataChannel), .end)
        let wrapHeld = await answer(312, 1)
        XCTAssertEqual(wrapHeld.heldBecause, .frameMissed, "wrap counterexample (read=1000, write=20, cap=1024, held=4, END=8) MUST HOLD")
        XCTAssertTrue(wrapHeld.stopSync)
        XCTAssertNil(wrapHeld.endData)
        _ = await finish(312)
    }
}
