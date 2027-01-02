import XCTest
import WhoopProtocol
import WhoopStore
import StrandCore

@MainActor
final class CollectorStandardHRContactTests: XCTestCase {
    private final class CaptureStore: StoreWriting {
        enum Failure: Error { case requested }

        var inserted: [Streams] = []
        var clocks: [WriteClock] = []
        var failNextInsert = false

        func insert(_ streams: Streams, deviceId: String, clock: WriteClock) async throws
            -> (hr: Int, rr: Int, events: Int, battery: Int,
                spo2: Int, skinTemp: Int, resp: Int, gravity: Int) {
            if failNextInsert {
                failNextInsert = false
                throw Failure.requested
            }
            inserted.append(streams)
            clocks.append(clock)
            return (streams.hr.count, streams.rr.count, streams.events.count,
                    streams.battery.count, streams.spo2.count, streams.skinTemp.count,
                    streams.resp.count, streams.gravity.count)
        }

        #if canImport(Compression)

        func enqueueRawBatch(_ meta: RawBatchMeta, frames: [[UInt8]]) async throws {}

        #endif
    }

    /// Only changes of contact are recorded, and they alone bring a save, without a single HR or R-R row. All thirty come
    /// before the first save gets its turn, so it takes them all.
    func testContactOnlyBatchAutoFlushesAtThreshold() async {
        let store = CaptureStore()
        let collector = Collector(store: store, deviceId: "whoop-5")

        var contact = StandardHRContact.supportedNotDetected
        for ts in 1_750_000_000..<1_750_000_030 {
            collector.ingestStandardHR(hr: 0, rr: [], contact: contact, atRecvMs: Int64(ts) * 1000 + 250)
            contact = contact == .supportedNotDetected ? .supportedDetected : .supportedNotDetected
        }
        for _ in 0..<10 where store.inserted.isEmpty { await Task.yield() }

        XCTAssertEqual(store.inserted.count, 1)
        XCTAssertEqual(store.clocks, [.phoneReceipt])
        guard let inserted = store.inserted.first else { return }
        XCTAssertTrue(inserted.hr.isEmpty)
        XCTAssertTrue(inserted.rr.isEmpty)
        XCTAssertEqual(inserted.events.count, 30)
    }

    /// The other half of the same rule, and the one that made the repin necessary: a run of identical
    /// readings records ONCE. At the ~1 Hz the standard profile actually arrives at, the old
    /// per-reading write was ~86,400 rows a day per device saying the same thing.
    func testARunOfIdenticalReadingsRecordsOnlyTheFirst() async {
        let store = CaptureStore()
        let collector = Collector(store: store, deviceId: "whoop-5")

        for ts in 1_750_000_000..<1_750_000_030 {
            collector.ingestStandardHR(hr: 0, rr: [], contact: .supportedNotDetected, atRecvMs: Int64(ts) * 1000)
        }
        // One event is no five, and the save that comes after five seconds has not had its turn.
        XCTAssertTrue(store.inserted.isEmpty)

        await collector.flushStandardHR()
        XCTAssertEqual(store.inserted.count, 1)
        XCTAssertEqual(store.inserted.first?.events.count, 1)
        XCTAssertEqual(store.inserted.first?.events.first?.ts, 1_750_000_000)
    }

    /// An hour on the table, with a number in every reading of the standard service and in the strap's own live frames.
    func testAnHourOnATableStoresNoHeartRateAndTheWordAboutContactAtOnce() async throws {
        let store = CaptureStore()
        let collector = Collector(store: store, deviceId: "strap")
        // A captured WHOOP 4.0 live frame of 60 bpm. Its clock is off, so it is dated by its arrival.
        let hex = "aa1800ff28020f3de10100003c0000000000000000000000b7e67942"
        let live = try XCTUnwrap(RawHistoryArchive.frame(hex: hex))
        let start = 1_750_000_000
        for second in 0..<3_600 {
            collector.ingestStandardHR(hr: 64, rr: [900], contact: .supportedNotDetected, family: .whoop4,
                                       atRecvMs: Int64(start + second) * 1000)
            if second % 60 == 0 { collector.ingest(live, receivedAt: start + second) }
            if second == 10 {
                for _ in 0..<1_000 where store.inserted.isEmpty { await Task.yield() }
                XCTAssertEqual(store.inserted.flatMap(\.events).count, 1, "the word waits for no other row")
            }
        }
        await collector.flush()
        await collector.flushStandardHR()
        XCTAssertTrue(store.inserted.flatMap(\.hr).isEmpty)
        XCTAssertTrue(store.inserted.flatMap(\.rr).isEmpty)
        XCTAssertEqual(store.inserted.flatMap(\.events).map(\.ts), [start])

        // The standard service has been silent for longer than its word holds. The frames are believed again.
        collector.ingest(live, receivedAt: start + 3_700)
        await collector.flush()
        XCTAssertEqual(store.inserted.flatMap(\.hr).map(\.bpm), [60])
    }

    func testWhoopStandardHRCollectorPersistsParsedContact() async {
        let store = CaptureStore()
        let collector = Collector(store: store, deviceId: "whoop-5")
        let rxMs: Int64 = 1_750_000_000_997

        collector.ingestStandardHR(
            hr: 72, rr: [1_000], contact: .supportedNotDetected, atRecvMs: rxMs
        )
        await collector.flushStandardHR()

        XCTAssertEqual(store.clocks, [.phoneReceipt])
        var expected = StandardHRMapping.samples(fromHR: 72, rr: [1_000], contact: .supportedNotDetected, atRecvMs: rxMs)
        expected.isOnlyCopy = true
        XCTAssertEqual(store.inserted, [expected])
    }

    func testWhoopStandardHRCollectorRebuffersContactAfterInsertFailure() async {
        let store = CaptureStore()
        store.failNextInsert = true
        let collector = Collector(store: store, deviceId: "whoop-5")

        collector.ingestStandardHR(
            hr: 73, rr: [], contact: .supportedDetected, atRecvMs: 1_750_000_001_123
        )
        await collector.flushStandardHR()
        XCTAssertTrue(store.inserted.isEmpty)

        await collector.flushStandardHR()
        XCTAssertEqual(store.inserted.first?.events, [
            WhoopEvent(
                ts: 1_750_000_001,
                kind: StandardHRMapping.contactEventKind,
                payload: ["contact": .string("supported_detected")]
            )
        ])
        XCTAssertEqual(store.inserted.first?.hr.first?.recvMs, 1_750_000_001_123)
    }

    /// The same case as Kotlin `StandardHrMappingTest.twoBeatsOfAReadingEndInTheirOwnSeconds`.
    func testTwoBeatsOfAReadingEndInTheirOwnSeconds() async {
        let store = CaptureStore()
        let collector = Collector(store: store, deviceId: "strap")
        collector.ingestStandardHR(hr: 81, rr: [740, 3_001, 745], family: .whoop5, atRecvMs: 1_000_250)
        await collector.flushStandardHR()
        XCTAssertEqual(store.inserted.flatMap(\.rr).map(\.ts), [999, 1_000])
        XCTAssertEqual(store.inserted.flatMap(\.rr).map(\.rrMs), [740, 745])
    }

    func testRrFamilyIsCapturedAtIngressAndSurvivesRetry() async {
        let store = CaptureStore()
        let collector = Collector(store: store, deviceId: "strap")
        collector.ingestStandardHR(hr: 60, rr: [1000], family: .whoop5, atRecvMs: 100_001)
        collector.ingestStandardHR(hr: 60, rr: [1001], family: .whoop4, atRecvMs: 101_002)
        collector.ingestStandardHR(hr: 60, rr: [1002], atRecvMs: 102_003)
        store.failNextInsert = true
        await collector.flushStandardHR()
        XCTAssertTrue(store.inserted.isEmpty)
        await collector.flushStandardHR()
        // A WHOOP 4 standard-BLE beat is labelled now (`whoop4Standard`) where it used to be left
        // unlabelled: that NULL is what let a partial type-47 offload hide live intervals, so the
        // assertion moves to the new shape. Only a beat with NO family stays nil.
        XCTAssertEqual(store.inserted.flatMap(\.rr).map(\.srcChannel),
                       [.whoop5Standard, .whoop4Standard, nil])
        XCTAssertEqual(store.inserted.flatMap(\.rr).map(\.rrMs), [1000, 1001, 1002])
    }
}
