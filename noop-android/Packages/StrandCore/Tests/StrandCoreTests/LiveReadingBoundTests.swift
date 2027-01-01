import XCTest
import StrandCore
import WhoopProtocol
import WhoopStore

/// A live reading waits in memory for four others, or for five seconds, and for nothing else: not for the end of a block, and
/// not for a strap that says no more.
@MainActor
final class LiveReadingBoundTests: XCTestCase {
    private let now = Int(Date().timeIntervalSince1970)
    private let strap = "strap"

    private func le32(_ value: Int) -> [UInt8] { (0..<4).map { UInt8((value >> (8 * $0)) & 0xff) } }

    private func wristOff(saying unix: Int) -> [UInt8] { frameFromPayload([0] + le32(unix), type: 48, seq: 1, cmd: 10) }

    private func heartRate(saying unix: Int) -> [UInt8] {
        frameFromPayload(Array(le32(unix).dropFirst()) + [0, 0, 68, 0], type: 40, seq: 1, cmd: UInt8(unix & 0xff))
    }

    private func end(trim: Int) -> [UInt8] {
        frameFromPayload(le32(now) + [0, 0] + le32(0) + le32(trim) + [1, 2, 3, 4], type: 49, seq: 0, cmd: 2)
    }

    private func heartRates(_ store: WhoopStore) async throws -> [Int] {
        try await store.hrSamples(deviceId: strap, from: now - 86_400, to: now + 86_400, limit: 1_000).map(\.ts)
    }

    private func events(_ store: WhoopStore) async throws -> [Int] {
        try await store.events(deviceId: strap, from: now - 86_400, to: now + 86_400, limit: 1_000).map(\.ts)
    }

    /// Looks until `rows` gives `count` rows or the time is over.
    private func look(_ seconds: Double, for count: Int, _ rows: () async throws -> [Int]) async throws -> [Int] {
        let until = Date().addingTimeInterval(seconds)
        var found = try await rows()
        while found.count < count, Date() < until {
            try await Task.sleep(nanoseconds: 50_000_000)
            found = try await rows()
        }
        return found
    }

    func testTheFifthReadingBringsAllOfThemIntoTheStore() async throws {
        let store = try await WhoopStore.inMemory()
        let collector = Collector(store: store, deviceId: strap)
        for second in 0..<CollectorPolicy.readingsPerSave {
            collector.ingestStandardHR(hr: 60, rr: [500, 500], atRecvMs: Int64(now + second) * 1_000)
        }
        let standard = try await look(2, for: 5) { try await self.heartRates(store) }
        XCTAssertEqual(standard, Array(now..<(now + 5)))

        for second in 10..<(10 + CollectorPolicy.readingsPerSave) {
            collector.ingest(heartRate(saying: now + second), receivedAt: now + second)
        }
        let own = try await look(2, for: 10) { try await self.heartRates(store) }
        XCTAssertEqual(own, Array(now..<(now + 5)) + Array((now + 10)..<(now + 15)))
    }

    /// A strap can speak on both services at once. The fifth reading is the fifth, whichever service brings it.
    func testTheBoundIsForBothServicesTogether() async throws {
        for standardIsLast in [true, false] {
            let store = try await WhoopStore.inMemory()
            let collector = Collector(store: store, deviceId: strap)
            for second in 0..<CollectorPolicy.readingsPerSave {
                if (second % 2 == 0) == standardIsLast {
                    collector.ingestStandardHR(hr: 60, rr: [], atRecvMs: Int64(now + second) * 1_000)
                } else {
                    collector.ingest(heartRate(saying: now + second), receivedAt: now + second)
                }
            }
            let stored = try await look(2, for: 5) { try await self.heartRates(store) }
            XCTAssertEqual(stored, Array(now..<(now + 5)))
        }
    }

    /// Nothing comes after it, on either service.
    func testAReadingThatNothingFollowsIsStoredToo() async throws {
        let store = try await WhoopStore.inMemory()
        let collector = Collector(store: store, deviceId: strap)
        collector.ingestStandardHR(hr: 60, rr: [], atRecvMs: Int64(now) * 1_000)
        collector.ingest(wristOff(saying: now), receivedAt: now)
        let rates = try await look(3 * CollectorPolicy.longestWait, for: 1) { try await self.heartRates(store) }
        let seen = try await look(1, for: 1) { try await self.events(store) }
        XCTAssertEqual(rates, [now])
        XCTAssertEqual(seen, [now])
    }

    /// The iPhone hands over what waited on its disk with such a collector, and answers for each save itself.
    func testACollectorThatIsToStoreOnlyWhenToldDoesSo() async throws {
        let store = try await WhoopStore.inMemory()
        let collector = Collector(store: store, deviceId: strap, policy: CollectorPolicy(maxFrames: .max, maxInterval: .infinity))
        for second in 0..<100 { collector.ingest(heartRate(saying: now + second), receivedAt: now + second) }
        collector.ingestStandardHR(hr: 60, rr: [], atRecvMs: Int64(now + 200) * 1_000)
        try await Task.sleep(nanoseconds: 200_000_000)
        let before = try await heartRates(store)
        XCTAssertEqual(before, [])
        await collector.flush()
        await collector.flushStandardHR()
        let after = try await heartRates(store)
        XCTAssertEqual(after.count, 101)
    }

    /// The link drops before the strap closes the block, and the next sync throws the block away. The event went both ways.
    /// Then the strap sends the block again, and the event is still one.
    func testAnEventOfASyncThatBrokeOffIsKeptAndStandsOnce() async throws {
        for off in [0, 7_200] {
            let store = try await WhoopStore.inMemory()
            let collector = Collector(store: store, deviceId: strap)
            var told = 0
            let backfiller = Backfiller(store: store, deviceId: strap, ackTrim: { _, _ in told += 1 })
            let clock = ClockRef(device: now - off, wall: now)
            collector.clockRef = clock
            backfiller.clockRef = clock
            let event = wristOff(saying: now - off)

            backfiller.begin(family: .whoop4)
            await backfiller.ingest(event)
            collector.ingest(event, receivedAt: now)
            backfiller.linkEnded()
            await collector.flush()
            backfiller.begin(family: .whoop4)
            let kept = try await events(store)
            XCTAssertEqual(kept, [now], "\(off)")

            await backfiller.ingest(event)
            await backfiller.ingest(end(trim: 1))
            XCTAssertEqual(told, 1)
            let once = try await events(store)
            XCTAssertEqual(once, [now], "\(off)")
        }
    }

    /// The strap counts whole seconds and its answer takes a moment, so a right clock often answers one second less. A reading
    /// then keeps its own second, in which history brings it again.
    func testAnAnswerWithinASecondMovesNothing() async throws {
        let store = try await WhoopStore.inMemory()
        let collector = Collector(store: store, deviceId: strap)
        collector.clockRef = ClockRef(device: now - 1, wall: now)
        collector.ingest(heartRate(saying: now - 1), receivedAt: now)
        collector.ingest(wristOff(saying: now - 1), receivedAt: now)
        await collector.flush()
        let rates = try await heartRates(store), seen = try await events(store)
        XCTAssertEqual(rates, [now - 1])
        XCTAssertEqual(seen, [now - 1])
    }
}
