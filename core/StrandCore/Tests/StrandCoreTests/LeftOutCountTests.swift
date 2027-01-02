import XCTest
import StrandAnalytics
import StrandCore
import WhoopProtocol
import WhoopStore

/// Nothing the strap sent goes away without a count and a line in its log (STRAP-051, STRAP-052).
@MainActor
final class LeftOutCountTests: XCTestCase {
    private final class SpyStore: StoreWriting, BackfillStoreWriting {
        struct Refused: Error {}
        var refuses = false
        var inserted: [Streams] = []
        var owners: [String] = []
        func insert(_ streams: Streams, deviceId: String, clock: WriteClock) async throws
            -> (hr: Int, rr: Int, events: Int, battery: Int,
                spo2: Int, skinTemp: Int, resp: Int, gravity: Int) {
            if refuses { throw Refused() }
            inserted.append(streams)
            owners.append(deviceId)
            return (streams.hr.count, streams.rr.count, 0, 0, 0, 0, 0, streams.gravity.count)
        }
        #if canImport(Compression)
        func enqueueRawBatch(_ meta: RawBatchMeta, frames: [[UInt8]]) async throws {}
        #endif
        func setCursor(_ name: String, _ value: Int) async throws {}
        func cursor(_ name: String) async throws -> Int? { nil }
        var heartRateTimes: [Int] { inserted.flatMap { $0.hr.map(\.ts) } }
    }

    private func le32(_ value: Int) -> [UInt8] { (0..<4).map { UInt8((value >> (8 * $0)) & 0xff) } }

    // MARK: - A sync

    /// A whole WHOOP 4 v25 record: its time at byte 11, and one g on the last axis.
    private func record(saying unix: Int) -> [UInt8] {
        var payload = [UInt8](repeating: 0, count: 73)
        payload.replaceSubrange(4..<8, with: le32(unix))
        payload[71] = 64
        return frameFromPayload(payload, type: 47, seq: 25)
    }

    private func end(trim: Int) -> [UInt8] {
        frameFromPayload(le32(1_780_000_000) + [0, 0] + le32(0) + le32(trim) + [1, 2, 3, 4], type: 49, seq: 0, cmd: 2)
    }

    func testASyncSaysHowMuchItLeftOutAndWhyAndCountsAHeldBlockOnce() async {
        let now = Int(Date().timeIntervalSince1970)
        var broken = record(saying: now - 60)
        broken[broken.count - 1] ^= 0xFF
        let block = [record(saying: now - 60), record(saying: now + 365 * 86_400), broken,
                     frameFromPayload([1, 2, 3], type: 53)]
        var archiveWorks = false
        var lines: [String] = []
        let store = SpyStore()
        let backfiller = Backfiller(store: store, deviceId: "strap", ackTrim: { _, _ in }, log: { lines.append($0) },
                                    rejectedSink: { _, _, _ in archiveWorks })

        backfiller.begin(family: .whoop4)
        for frame in block + [end(trim: 1)] { await backfiller.ingest(frame) }
        XCTAssertEqual(backfiller.sessionLeftOut.total, 0, "the strap keeps this block and sends it again")

        archiveWorks = true
        backfiller.begin(family: .whoop4)
        for frame in block + [end(trim: 1)] { await backfiller.ingest(frame) }
        XCTAssertEqual(backfiller.sessionLeftOut.counts, ["impossibleDate": 1, "failedCheck": 1, "unknownType": 1])
        await backfiller.ingest(frameFromPayload([], type: 49, seq: 0, cmd: 3))
        backfiller.linkEnded()
        XCTAssertEqual(lines.filter { $0.hasPrefix("Backfill: left out 1 ") }.count, 3, "one line for each, once")
    }

    // MARK: - Live

    func testReadingsThatCameBeforeTheStoreAreStoredWithTheirOwnTimes() async {
        var hold = LiveHold(limit: 2)
        for second in [100, 101, 102] {
            hold.add(hr: 60, rr: [], contact: nil, family: .whoop4, atRecvMs: Int64(second) * 1000)
        }
        let store = SpyStore()
        var lines: [String] = []
        let collector = Collector(store: store, deviceId: "strap", log: { lines.append($0) })
        hold.drain(into: collector)
        await collector.flushStandardHR()
        XCTAssertEqual(store.heartRateTimes, [101, 102])
        XCTAssertEqual(collector.sessionLeftOut.counts, ["storeNotReady": 1])
        XCTAssertEqual(lines.filter { $0.contains("(storeNotReady)") }.count, 1)
        hold.drain(into: collector)
        XCTAssertEqual(collector.sessionLeftOut.total, 1, "a hold that was handed on is empty")
    }

    func testReadingsAStoreRefusedGoToTheCollectorThatReplacesItsOwn() async {
        let closed = SpyStore(), open = SpyStore()
        closed.refuses = true
        let old = Collector(store: closed, deviceId: "strap"), new = Collector(store: open, deviceId: "strap")
        old.ingestStandardHR(hr: 60, rr: [], atRecvMs: 100_000)
        await old.flushStandardHR()
        new.ingestStandardHR(hr: 61, rr: [], atRecvMs: 101_000)
        new.takeOver(from: old)
        await new.flushStandardHR()
        XCTAssertEqual(open.heartRateTimes, [100, 101])
        let other = Collector(store: open, deviceId: "another strap")
        old.ingestStandardHR(hr: 62, rr: [], atRecvMs: 102_000)
        other.takeOver(from: old)
        await other.flushStandardHR()
        XCTAssertEqual(open.heartRateTimes, [100, 101, 102])
        XCTAssertEqual(open.owners.last, "strap", "never under another strap's name")
        XCTAssertEqual(other.sessionLeftOut.total, 0)
    }

    /// The store refuses a write, and the user changes to another strap. What the first one sent stays its own: the
    /// readings that were refused, and those whose write fails only after the change.
    func testReadingsStayTheirStrapsWhenTheUserChangesStraps() async {
        let store = SpyStore(), now = 1_790_000_000
        let collector = Collector(store: store, deviceId: "first")
        store.refuses = true
        collector.ingest(live(saying: now), receivedAt: now)
        collector.ingestStandardHR(hr: 60, rr: [], atRecvMs: Int64(now + 1) * 1000)
        await collector.flush()
        await collector.flushStandardHR()
        collector.deviceId = "second"
        await collector.flush()
        XCTAssertEqual(store.owners, [])

        store.refuses = false
        collector.ingestStandardHR(hr: 70, rr: [], atRecvMs: Int64(now + 2) * 1000)
        await collector.flushStandardHR()
        XCTAssertEqual(store.owners, ["first", "first", "second"])
        XCTAssertEqual(store.heartRateTimes, [now, now + 1, now + 2])
        await collector.flush()
        XCTAssertEqual(store.owners.count, 3, "once")
    }

    /// A live reading as the strap sends it: the second its clock shows, and a heart rate.
    private func live(saying unix: Int) -> [UInt8] {
        frameFromPayload(Array(le32(unix).dropFirst()) + [0, 0, 68, 0], type: 40, seq: 1, cmd: UInt8(unix & 0xff))
    }

    /// Nothing waits for the strap's answer about its clock, and nothing is thrown away while there is none.
    func testLiveReadingsAreStoredAtTheTimeTheyCameWhateverTheStrapsClockShows() async {
        let now = 1_790_000_000
        let store = SpyStore()
        let collector = Collector(store: store, deviceId: "strap")
        // Two hours behind; then the clock is set while the link is up; then it is lost and counts from its start.
        let sent = [(now - 7_200, now), (now - 7_199, now + 1), (now + 2, now + 2), (31_000_000, now + 3), (31_000_001, now + 4)]
        for (says, came) in sent { collector.ingest(live(saying: says), receivedAt: came) }
        await collector.flush()
        XCTAssertEqual(store.heartRateTimes, Array(now...(now + 4)))
        // Handed over late by a phone that slept. The strap's clock is right, so the reading keeps its own time.
        let late = SpyStore()
        let other = Collector(store: late, deviceId: "strap")
        other.ingest(live(saying: now - 300), receivedAt: now)
        await other.flush()
        XCTAssertEqual(late.heartRateTimes, [now - 300])
        XCTAssertEqual(collector.sessionLeftOut.total, 0)
    }

    /// A strap that feels no skin still sends a number.
    func testANumberWithoutSkinContactIsNoHeartRate() async {
        let store = SpyStore()
        let collector = Collector(store: store, deviceId: "strap")
        collector.ingestStandardHR(hr: 72, rr: [830], contact: .supportedNotDetected, atRecvMs: 100_000)
        collector.ingestStandardHR(hr: 73, rr: [], contact: .supportedDetected, atRecvMs: 101_000)
        collector.ingestStandardHR(hr: 74, rr: [], contact: .unsupported, atRecvMs: 102_000)
        await collector.flushStandardHR()
        XCTAssertEqual(store.heartRateTimes, [101, 102], "a strap that cannot tell about contact is believed")
    }
}
