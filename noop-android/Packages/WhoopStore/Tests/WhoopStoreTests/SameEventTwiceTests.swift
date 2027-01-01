import XCTest
import GRDB
import WhoopProtocol
@testable import WhoopStore

/// The strap sends an event when it happens and again with its history. It is one event, also when its clock is off and the two
/// copies are dated by two rules.
final class SameEventTwiceTests: XCTestCase {
    private let strap = "strap", now = 1_790_000_000

    private func le32(_ value: Int) -> [UInt8] { (0..<4).map { UInt8((value >> (8 * $0)) & 0xff) } }

    private func batteryLevel(saying unix: Int, tenths: Int = 0x0201) -> ParsedFrame {
        let level: [UInt8] = [UInt8(tenths & 0xff), UInt8(tenths >> 8), 0, 0, 0xd8, 0x0e]
        return parseFrame(frameFromPayload([0] + le32(unix) + [0, 0, 0, 0, 0] + level + [UInt8](repeating: 0, count: 11),
                                           type: 48, seq: 1, cmd: 3))
    }

    private func wristOff(saying unix: Int) -> ParsedFrame {
        parseFrame(frameFromPayload([0] + le32(unix), type: 48, seq: 1, cmd: 10))
    }

    /// The frames as the strap sends them live, with a clock that is `off` seconds behind.
    private func live(_ frames: [ParsedFrame], off: Int, at: Int) -> Streams {
        var clock = LiveClock(offset: off)
        return extractStreams(frames, receivedAt: frames.map { _ in at }, clock: &clock, family: .whoop4)
    }

    private func history(_ frames: [ParsedFrame], off: Int) -> Streams {
        extractHistoricalStreams(frames, deviceClockRef: now - off, wallClockRef: now, family: .whoop4, wallNow: now)
    }

    private func kinds(_ store: WhoopStore) async throws -> [String] {
        try await store.syncRead { db in try String.fetchAll(db, sql: "SELECT kind FROM event ORDER BY ts, kind") }
    }

    private func levels(_ store: WhoopStore) async throws -> [Int] {
        try await store.syncRead { db in try Int.fetchAll(db, sql: "SELECT ts FROM battery ORDER BY ts") }
    }

    func testTheSameEventLiveAndFromHistoryIsOneRow() async throws {
        // A right clock, one that is off by less than a day, and one that is off by more.
        for off in [0, 7_200, -7_200, 3 * 86_400 + 77] {
            let frames = [batteryLevel(saying: now - off), wristOff(saying: now - off)]
            for liveFirst in [true, false] {
                let store = try await WhoopStore.inMemory()
                let copies = [live(frames, off: off, at: now), history(frames, off: off)]
                for copy in (liveFirst ? copies : copies.reversed()) + copies {
                    _ = try await store.insert(copy, deviceId: strap, clock: .strapClockRaw)
                }
                let events = try await kinds(store), battery = try await levels(store)
                XCTAssertEqual(events, ["BATTERY_LEVEL(3)", "WRIST_OFF(10)"], "\(off) \(liveFirst)")
                XCTAssertEqual(battery.count, 1, "\(off) \(liveFirst)")
                XCTAssertEqual(battery, [now], "whichever copy comes first has the right time")
            }
        }
    }

    /// The clock was days slow when the event came, and was set since. The strap goes on sending the block, and says nothing of the
    /// old clock any more.
    func testAnEventIsKnownAgainAfterTheClockWasSetHoweverFarItWasOff() async throws {
        let slow = 3 * 86_400
        let store = try await WhoopStore.inMemory()
        let frames = [batteryLevel(saying: now - slow), wristOff(saying: now - slow)]
        for copy in [history(frames, off: slow), history(frames, off: 0), live(frames, off: 0, at: now)] {
            _ = try await store.insert(copy, deviceId: strap, clock: .strapClockRaw)
        }
        let events = try await kinds(store), battery = try await levels(store)
        XCTAssertEqual(events, ["BATTERY_LEVEL(3)", "WRIST_OFF(10)"])
        XCTAssertEqual(battery, [now])
    }

    /// A clock that is fast shows this moment for an event of days ago, and the strap brings it when that moment has come.
    func testAnEventOfAFastClockIsOneEventAtTheRightTimeWheneverItIsRead() async throws {
        for (fast, setSince) in [(7_200, false), (3 * 86_400, true)] {
            let store = try await WhoopStore.inMemory()
            let frames = [batteryLevel(saying: now), wristOff(saying: now)], happened = now - fast
            let late = extractHistoricalStreams(frames, deviceClockRef: now + (setSince ? 0 : fast), wallClockRef: now, family: .whoop4, wallNow: now)
            if !setSince { XCTAssertEqual(late.events.map(\.ts), [happened, happened]) }
            for copy in [live(frames, off: -fast, at: happened), late] {
                _ = try await store.insert(copy, deviceId: strap, clock: .strapClockRaw)
            }
            let battery = try await levels(store), events = try await kinds(store)
            XCTAssertEqual(battery, [happened])
            XCTAssertEqual(events.count, 2)
        }
    }

    /// The clock was put back to the right time, so it shows seconds that it has shown before. What the two events say tells them apart.
    func testTwoEventsWithOneSecondOfTheStrapAreTwoWhenTheySayAnotherThing() async throws {
        let store = try await WhoopStore.inMemory(), slow = 3 * 86_400
        _ = try await store.insert(live([batteryLevel(saying: now - slow)], off: slow, at: now), deviceId: strap, clock: .strapClockRaw)
        _ = try await store.insert(history([batteryLevel(saying: now - slow, tenths: 0x01f4)], off: 0), deviceId: strap, clock: .strapClockRaw)
        let battery = try await levels(store)
        XCTAssertEqual(battery, [now - slow, now])
    }

    /// A clock that lost its power begins at the same second each time, so there the second says nothing days later.
    func testTheSameSecondAfterEachFallTo1970IsAnotherEvent() async throws {
        let store = try await WhoopStore.inMemory(), sec = 90_000
        for day in [0, 9] {
            let at = now - day * 86_400
            _ = try await store.insert(live([wristOff(saying: sec)], off: at - sec, at: at), deviceId: strap, clock: .strapClockRaw)
        }
        let events = try await store.events(deviceId: strap, from: 0, to: Int.max, limit: 10)
        XCTAssertEqual(events.map(\.ts), [now - 9 * 86_400, now])
    }

    func testAnotherEventOfTheSameKindIsAnotherRow() async throws {
        let store = try await WhoopStore.inMemory()
        for second in 0..<3 {
            _ = try await store.insert(live([batteryLevel(saying: now - 7_200 + second)], off: 7_200, at: now + second),
                                       deviceId: strap, clock: .strapClockRaw)
        }
        // One that the phone never heard live, from the hour before.
        _ = try await store.insert(history([batteryLevel(saying: now - 10_800)], off: 7_200), deviceId: strap, clock: .strapClockRaw)
        let battery = try await levels(store), events = try await kinds(store)
        XCTAssertEqual(battery, [now - 3_600, now, now + 1, now + 2])
        XCTAssertEqual(events.count, 4)
        // Another strap has events of its own.
        _ = try await store.insert(history([batteryLevel(saying: now - 7_200)], off: 7_200), deviceId: "other", clock: .strapClockRaw)
        let after = try await kinds(store)
        XCTAssertEqual(after.count, 5)
    }

    func testAnEventSaysWhoseTimeItHas() async throws {
        let store = try await WhoopStore.inMemory()
        _ = try await store.insert(live([wristOff(saying: now - 7_200)], off: 7_200, at: now), deviceId: strap, clock: .strapClockCorrected)
        _ = try await store.insert(live([wristOff(saying: now + 60)], off: 0, at: now + 60), deviceId: strap, clock: .strapClockRaw)
        let events = try await store.events(deviceId: strap, from: 0, to: Int.max, limit: 10)
        XCTAssertEqual(events.map(\.ts), [now, now + 60])
        XCTAssertEqual(events.map(\.strapTs), [now - 7_200, nil])
        XCTAssertEqual(events.map { $0.payload["ts_source"] }, [.string("strap-clock-corrected"), nil])
    }

    /// Live rows have no other copy, so their save goes the way of the history cursor's.
    func testRowsThatNobodyElseHasAreForcedToTheDisk() async throws {
        let folder = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString, isDirectory: true)
        try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: folder) }
        let store = try await WhoopStore(path: folder.appendingPathComponent("whoop.sqlite").path)
        final class Seen: @unchecked Sendable { var statements: [String] = [] }
        let seen = Seen()
        try await store.dbWriter.writeWithoutTransaction { db in
            db.trace { event in
                guard case .statement(let statement) = event else { return }
                seen.statements.append(statement.sql)
            }
        }
        func isForced(_ onlyCopy: Bool, _ ts: Int) async throws -> Bool {
            seen.statements = []
            var streams = Streams(hr: [HRSample(ts: ts, bpm: 60)])
            streams.isOnlyCopy = onlyCopy
            let new = try await store.insert(streams, deviceId: strap, clock: .strapClockRaw)
            XCTAssertEqual(new.hr, 1)
            guard let forced = seen.statements.firstIndex(where: { $0.contains("synchronous = FULL") }),
                  let commit = seen.statements.firstIndex(where: { $0.contains("COMMIT") }),
                  let everyday = seen.statements.lastIndex(where: { $0.contains("synchronous = NORMAL") }) else { return false }
            return forced < commit && commit < everyday
        }
        let live = try await isForced(true, now)
        let history = try await isForced(false, now + 1)
        XCTAssertTrue(live)
        XCTAssertFalse(history)
    }
}
