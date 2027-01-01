import XCTest
import StrandCore
import WhoopProtocol
import WhoopStore

/// What the strap says its clock is, what is done about it, and which day a record gets. A guess is no answer: it sets
/// nothing, moves nothing and is written down nowhere.
final class StrapClockTests: XCTestCase {
    private var now = 0

    /// XCTest makes every test before it runs the first one, and a whole run takes minutes. What a phone does here goes by the time it is.
    override func setUp() { now = Int(Date().timeIntervalSince1970) }
    private let day = 86_400

    private func le32(_ value: Int) -> [UInt8] { (0..<4).map { UInt8((value >> (8 * $0)) & 0xff) } }

    /// A real WHOOP 4.0 record of one second that says another time: the four bytes at 11, and a checksum that fits.
    private func record(saying unix: Int) throws -> [UInt8] {
        var frame = try XCTUnwrap(RawHistoryArchive.frame(hex: "aa50000c2f190013390000140d2b6a4075010068a2010032fdbcfd98fdd3fdccfd47ffb00366064f073e06c103d3016cffa2fc87fa2ffae5fdbe03140675060c0510012dff1bfec0018f3c500500010068dc8f44"))
        frame.replaceSubrange(11..<15, with: le32(unix))
        frame.replaceSubrange((frame.count - 4)..., with: le32(Int(crc32(Array(frame[4..<(frame.count - 4)])))))
        return frame
    }

    private func end(trim: Int) -> [UInt8] {
        frameFromPayload(le32(now) + [0, 0] + le32(0) + le32(trim) + [1, 2, 3, 4], type: 49, seq: 0, cmd: 2)
    }

    // MARK: - What to do about the clock (STRAP-053)

    func testTheClockIsLeftOrSetOrAskedAbout() {
        func answer(_ strap: Int?, paired: Int? = nil) -> ClockAnswer {
            ClockPolicy.answer(deviceClock: strap, wallNow: now, firstPaired: paired)
        }
        XCTAssertEqual(answer(now - 1), .leave)
        XCTAssertEqual(answer(now - 40), .set(differenceSec: 40))
        XCTAssertEqual(answer(now + 40), .set(differenceSec: -40))
        XCTAssertEqual(answer(now - 3_600), .set(differenceSec: 3_600))
        XCTAssertEqual(answer(now - 3_601), .askFirst(differenceSec: 3_601))
        XCTAssertEqual(answer(now - 7_200), .askFirst(differenceSec: 7_200))
        XCTAssertEqual(answer(now + 7_200), .askFirst(differenceSec: -7_200))
        XCTAssertEqual(answer(5_000), .set(differenceSec: now - 5_000), "1970: it fell back when it had no power")
        XCTAssertEqual(answer(nil), .notRead)
        // It reads a time from before it was paired, which cannot be now.
        XCTAssertEqual(answer(now - 7_200, paired: now - 60), .set(differenceSec: 7_200))
        XCTAssertEqual(answer(now - 7_200, paired: now - 30 * day), .askFirst(differenceSec: 7_200))
        XCTAssertEqual(answer(now - 7_200, paired: now + day), .askFirst(differenceSec: 7_200))
    }

    func testTheClockIsReadFromTheAnswerOfEitherStrap() {
        func whoop5(result: UInt8) -> [UInt8] {
            puffinCommandFrame(cmd: 11, seq: 3, payload: [9, result] + le32(now - 40) + [0, 0], type: 36)
        }
        func whoop4(result: UInt8) -> [UInt8] {
            frameFromPayload([9, result] + le32(now - 40), type: 36, seq: 3, cmd: 11)
        }
        let read = ClockRef(device: now - 40, wall: now)
        XCTAssertEqual(ClockCorrelation.clockRef(from: whoop5(result: 1), family: .whoop5, wall: now), read)
        XCTAssertEqual(ClockCorrelation.clockRef(from: whoop4(result: 1), family: .whoop4, wall: now), read)
        XCTAssertEqual(ClockCorrelation.clockRef(from: whoop4(result: 0), family: .whoop4, wall: now), read)
        XCTAssertNil(ClockCorrelation.clockRef(from: whoop5(result: 0), family: .whoop5, wall: now))
        XCTAssertNil(ClockCorrelation.clockRef(from: whoop5(result: 2), family: .whoop5, wall: now))
        XCTAssertNil(ClockCorrelation.clockRef(from: whoop4(result: 2), family: .whoop4, wall: now))
        var damaged = whoop5(result: 1)
        damaged[14] ^= 0xFF
        XCTAssertNil(ClockCorrelation.clockRef(from: damaged, family: .whoop5, wall: now))
    }

    func testAStrapIsAskedAgainUntilItAnswersOrStaysSilent() {
        let guess = ClockRef(device: now - 2 * day, wall: now, source: .guess)
        XCTAssertEqual(ClockCorrelation.reading(nil, timesAsked: 1), .notReadYet)
        XCTAssertEqual(ClockCorrelation.reading(guess, timesAsked: 1), .notReadYet)
        XCTAssertEqual(ClockCorrelation.reading(guess, timesAsked: BackfillContinuation.clockAsksPerLink), .noAnswer)
        XCTAssertEqual(ClockCorrelation.reading(ClockRef(device: now, wall: now), timesAsked: 9), .read)
    }

    func testAPairFromAnOlderBuildIsStillRead() throws {
        let old = try JSONDecoder().decode(ClockRef.self, from: Data(#"{"device":5,"wall":7}"#.utf8))
        XCTAssertEqual(old, ClockRef(device: 5, wall: 7))
    }

    // MARK: - The day of a record (K049, K302, STRAP-018)

    /// The days a WHOOP 4.0's records are stored on. It has not been worn for two days, so its newest record is two
    /// days old, and that says nothing about its clock.
    @MainActor
    private func stored(_ recorded: [Int], clock: ClockRef?) async throws -> (days: [Int], withoutClock: Int) {
        let folder = FileManager.default.temporaryDirectory.appendingPathComponent("clock-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: folder) }
        let store = try await WhoopStore(path: folder.appendingPathComponent("core.sqlite").path)
        let backfiller = Backfiller(store: store, deviceId: "strap", ackTrim: { _, _ in })
        backfiller.clockRef = clock
        backfiller.begin(family: .whoop4)
        for unix in recorded { await backfiller.ingest(try record(saying: unix)) }
        await backfiller.ingest(end(trim: 42))
        let rows = try await store.gravitySamples(deviceId: "strap", from: 0, to: Int.max, limit: 10)
        return (rows.map(\.ts).sorted(), backfiller.syncAnswer.blocksWithoutClock)
    }

    @MainActor
    func testThreeDaysOfHistoryKeepTheirDatesWhenTheStrapDidNotSayItsClock() async throws {
        let newest = now - 2 * day, recorded = [newest - 2 * day, newest - day, newest]
        let guessed = try await stored(recorded, clock: ClockRef(device: newest, wall: now, source: .guess))
        XCTAssertEqual(guessed.days, recorded)
        XCTAssertEqual(guessed.withoutClock, 1, "the sync says that the clock was not read")
        let silent = try await stored(recorded, clock: nil)
        XCTAssertEqual(silent.days, recorded)
        XCTAssertEqual(silent.withoutClock, 1)
        // The strap itself says that it is two days behind.
        let answered = try await stored(recorded, clock: ClockRef(device: newest, wall: now))
        XCTAssertEqual(answered.days, recorded.map { $0 + 2 * day })
        XCTAssertEqual(answered.withoutClock, 0)
    }

    // MARK: - All that the clock ever said (strap-21)

    /// The strap ran empty and began in 1970. Goose set it as soon as it had read it, so at this sync nobody hands over a clock, and
    /// the strap says that its records begin ten days ago.
    @MainActor
    func testWhatALostClockWroteGetsItsDayAndTheSameOneAtEverySync() async throws {
        let folder = FileManager.default.temporaryDirectory.appendingPathComponent("lost-\(UUID().uuidString)")
        defer { try? FileManager.default.removeItem(at: folder) }
        let store = try await WhoopStore.inMemory()
        try await StrapTimes.hear([ClockRef(device: 50_000, wall: now - 100)], from: "strap", in: store)
        let said = try await StrapTimes.hear([ClockRef(device: now - 90, wall: now - 90), ClockRef(device: 5, wall: now, source: .guess)],
                                             from: "strap", in: store)
        XCTAssertEqual(said.readings, [StrapTimes.Reading(device: 50_000, wall: now - 100), StrapTimes.Reading(device: now - 90, wall: now - 90)])
        let others = try await StrapTimes.of("another", in: store)
        XCTAssertNil(others.latest)
        let backfiller = Backfiller(store: store, deviceId: "strap", ackTrim: { _, _ in }, archives: RawHistoryArchives(root: folder))
        for _ in 0..<2 {
            backfiller.sessionOldestUnix = now - 10 * day
            backfiller.sessionNewestUnix = now - 60
            backfiller.rangeReadUnix = now
            backfiller.begin(family: .whoop4)
            for unix in [now - 3 * day, 40_000] { await backfiller.ingest(try record(saying: unix)) }
            await backfiller.ingest(end(trim: 42))
            XCTAssertEqual(backfiller.syncAnswer.blocksWithoutClock, 0)
            XCTAssertEqual(backfiller.sessionLeftOut.total, 0)
            let days = try await store.gravitySamples(deviceId: "strap", from: 0, to: Int.max, limit: 10).map(\.ts).sorted()
            XCTAssertEqual(days.count, 2)
            XCTAssertEqual(days.first, now - 3 * day)
            XCTAssertLessThanOrEqual(abs((days.last ?? 0) - (now - 10_100)), 150)
        }
    }

    private func whoop(_ id: String, _ status: DeviceStatus, addedAt: Int) -> PairedDevice {
        PairedDevice(id: id, brand: "WHOOP", model: "WHOOP MG", peripheralId: "address of " + id, sourceKind: .liveBLE,
                     capabilities: [.hr], status: status, addedAt: addedAt, lastSeenAt: addedAt)
    }

    /// A strap that lay empty in a drawer says its old time once, before anybody has read its serial.
    func testWhatAStrapSaidGoesAlongWhenItGetsTheIdOfItsSerial() async throws {
        let store = try await WhoopStore.inMemory(), registry = store.deviceRegistry
        let old = "whoop-4DD70E24", serial = "whoop-MGB1234567"
        try registry.add(whoop(old, .active, addedAt: now - 500))
        try await StrapTimes.hear([ClockRef(device: 50_000, wall: now - 100)], from: old, in: store)
        XCTAssertTrue(try registry.adoptSerialIdentity(from: old, to: serial))
        try await StrapTimes.hear([ClockRef(device: now - 90, wall: now - 90)], from: serial, in: store)
        // One that was on its way still says the old id.
        try await StrapTimes.hear([ClockRef(device: now - 5_000, wall: now - 80)], from: old, in: store)
        let known = try await StrapTimes.of(serial, in: store), byTheOldId = try await StrapTimes.of(old, in: store)
        XCTAssertEqual(known.readings.map(\.wall), [now - 100, now - 90, now - 80])
        XCTAssertEqual(byTheOldId, known, "the archive from before is filed under the old id")
        // The same strap was here before, under its serial.
        try registry.add(whoop(old, .active, addedAt: now - 60))
        try await StrapTimes.hear([ClockRef(device: 70, wall: now - 50)], from: old, in: store)
        XCTAssertTrue(try registry.adoptSerialIdentity(from: old, to: serial))
        let joined = try await StrapTimes.of(serial, in: store)
        XCTAssertEqual(joined.readings.map(\.wall), [now - 100, now - 90, now - 80, now - 50])
    }

    /// The entry of a strap that is not worn any more is merged into the one that stays. Its clock says nothing about that one.
    func testAMergedEntryBringsOnlyTheClockOfTheStrapThatStays() async throws {
        let store = try await WhoopStore.inMemory(), registry = store.deviceRegistry
        try registry.add(whoop("whoop-A", .archived, addedAt: now - 900))
        try registry.add(whoop("whoop-B", .active, addedAt: now - 500))
        try await StrapTimes.hear([ClockRef(device: 40_000, wall: now - 800)], from: "whoop-A", in: store)
        try await StrapTimes.hear([ClockRef(device: 50_000, wall: now - 400)], from: "whoop-B", in: store)
        _ = try store.foldWhoopRows(identityFrom: "whoop-B")
        var walls: [String: [Int]] = [:]
        for id in [WhoopRowFold.canonicalId, "whoop-A", "whoop-B"] {
            walls[id] = try await StrapTimes.of(id, in: store).readings.map(\.wall)
        }
        XCTAssertEqual(walls, [WhoopRowFold.canonicalId: [now - 400], "whoop-A": [now - 800], "whoop-B": [now - 400]])
    }

    /// They were kept at a sync that did not know the clock.
    func testRecordsThatWereKeptWithoutADayGetItOnceTheStrapHasSaidItsTime() async throws {
        let folder = FileManager.default.temporaryDirectory.appendingPathComponent("undated-\(UUID().uuidString)")
        defer { try? FileManager.default.removeItem(at: folder) }
        let archives = RawHistoryArchives(root: folder)
        let monthsOff = try record(saying: now - 200 * day)
        try archives.archive(for: "strap").keep([try record(saying: 40_000), try record(saying: 40_001), monthsOff], trim: 7,
                                                family: .whoop4, clock: nil)
        func look(_ store: WhoopStore) async throws -> Int {
            let done = try await archives.dateWhatWaits(into: store, whoops: ["strap"], active: "strap")
            XCTAssertEqual(done.failed, 0)
            return done.rows
        }
        let store = try await WhoopStore.inMemory(), empty = try await WhoopStore.inMemory()
        let unknown = try await look(store)
        XCTAssertEqual(unknown, 0)
        for one in [store, empty] {
            try await StrapTimes.hear([ClockRef(device: 50_000, wall: now)], from: "strap", in: one)
            let owed = try await RawHistoryArchives.unscored(in: one)
            XCTAssertNil(owed)
            let first = try await look(one)
            // The app can end before the scores are made. The next start does not find the records new, and still knows.
            let before = try await RawHistoryArchives.unscored(in: one), second = try await look(one)
            let after = try await RawHistoryArchives.unscored(in: one)
            XCTAssertEqual(first, 2, "a store that was put back from a backup gets them as well")
            XCTAssertEqual(second, 0)
            XCTAssertNotNil(after)
            XCTAssertEqual(before, after)
            let noted = after ?? 0
            try await RawHistoryArchives.areScored(noted - 1, in: one)
            let still = try await RawHistoryArchives.unscored(in: one)
            XCTAssertEqual(still, noted, "that pass began before they came")
            try await RawHistoryArchives.areScored(noted, in: one)
            let scored = try await RawHistoryArchives.unscored(in: one)
            XCTAssertNil(scored)
            let days = try await one.gravitySamples(deviceId: "strap", from: 0, to: Int.max, limit: 10).map(\.ts).sorted()
            XCTAssertEqual(days.count, 2, "the one that only the strap's range speaks against stays without")
            XCTAssertLessThanOrEqual(abs((days.first ?? 0) - (now - 10_000)), 150)
        }
        let kept = try archives.archive(for: "strap").undatedFiles().flatMap { try RawHistoryArchive.records(in: $0) }
        XCTAssertEqual(kept.count, 3, "nothing is taken out of the archive")
    }

    /// The strap says its range once and is synced many times. The second sync has to judge as the first did.
    @MainActor
    func testARangeIsGoodForEverySyncOfItsStrap() async throws {
        let folder = FileManager.default.temporaryDirectory.appendingPathComponent("range-\(UUID().uuidString)")
        defer { try? FileManager.default.removeItem(at: folder) }
        let backfiller = Backfiller(store: try await WhoopStore.inMemory(), deviceId: "strap", ackTrim: { _, _ in },
                                    archives: RawHistoryArchives(root: folder))
        func isLeftOut(_ unix: Int) async throws -> Bool {
            backfiller.begin(family: .whoop4)
            await backfiller.ingest(try record(saying: unix))
            await backfiller.ingest(end(trim: 42))
            return backfiller.sessionLeftOut.count(.impossibleDate) == 1
        }
        backfiller.sessionOldestUnix = now - 10 * day
        backfiller.sessionNewestUnix = now - day
        backfiller.rangeReadUnix = now
        for _ in 0..<2 {
            let monthsOff = try await isLeftOut(now - 200 * day), lastNight = try await isLeftOut(now - 3_600)
            XCTAssertTrue(monthsOff)
            XCTAssertFalse(lastNight)
        }
        backfiller.deviceId = "another"
        let others = try await isLeftOut(now - 200 * day)
        XCTAssertFalse(others, "one strap's range says nothing about another's records")
    }

    /// While history is not acknowledged the strap sends the same block at every sync.
    func testTheAnswerOfTheStrapIsKeptWithEveryFrameAndOnce() throws {
        let folder = FileManager.default.temporaryDirectory.appendingPathComponent("kept-\(UUID().uuidString)")
        defer { try? FileManager.default.removeItem(at: folder) }
        let archive = RawHistoryArchive(directory: folder)
        let undated = try record(saying: now + 365 * day)
        var unreadable = try record(saying: now - day)
        unreadable[30] ^= 0xFF
        let first = ClockRef(device: now - 40, wall: now), later = ClockRef(device: now, wall: now + 900)
        let guess = ClockRef(device: now - 2 * day, wall: now, source: .guess)
        for clock in [guess, nil, first, later, nil] {
            try archive.keep([undated, unreadable], trim: 7, family: .whoop4, clock: clock)
        }
        for file in try archive.undatedFiles() + archive.unreadableFiles() {
            XCTAssertEqual(try RawHistoryArchive.records(in: file).map(\.clock), [nil, first], file.lastPathComponent)
        }
    }
}
