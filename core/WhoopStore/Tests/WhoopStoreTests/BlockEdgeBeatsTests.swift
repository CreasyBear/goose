import XCTest
import GRDB
import WhoopProtocol
@testable import WhoopStore

/// The strap hands its history over in blocks, and the last beat of one can stand in the same second as the first beat of
/// the next. Where the strap cuts its blocks must change nothing in the store.
final class BlockEdgeBeatsTests: XCTestCase {
    private let strap = "mg"

    /// The rows of a block, one record per second from `second` on, dated as the reader dates them.
    private func block(_ second: Int, _ records: [[Int]]) -> Streams {
        var streams = Streams()
        for (place, beats) in records.enumerated() {
            streams.gravity.append(GravitySample(ts: second + place, x: 0, y: 0, z: 1))
            streams.rr += RrBatchTimestamps.spread(frameTs: second + place, rrMs: beats).map {
                RRInterval(ts: $0.ts, rrMs: $0.rrMs, srcChannel: .whoop5Historical, transport: .whoopHistorical, recordTs: second + place)
            }
        }
        return streams
    }

    private func beats(_ blocks: [Streams]) async throws -> [[Int]] {
        let store = try await WhoopStore.inMemory()
        for block in blocks { _ = try await store.insert(block, deviceId: strap, clock: .strapClockRaw) }
        return try await store.syncRead { db in
            try Row.fetchAll(db, sql: "SELECT ts, rrMs FROM rrInterval ORDER BY ts, ord, rrMs, seq").map { [$0["ts"], $0["rrMs"]] }
        }
    }

    /// The gate's case: a record at 1000 with a beat of 600 ms, and in the next block one at 1001 with 600 and 613 ms.
    func testTwoBeatsOfOneLengthAtTheEdgeOfTwoBlocksAreTwoBeats() async throws {
        let whole = try await beats([block(1_000, [[600], [600, 613]])])
        XCTAssertEqual(whole, [[1_000, 600], [1_000, 600], [1_001, 613]])
        let first = block(1_000, [[600]]), second = block(1_001, [[600, 613]])
        let cut = try await beats([first, second])
        XCTAssertEqual(cut, whole)
        let again = try await beats([first, second, second, first, second])
        XCTAssertEqual(again, whole, "a block that comes again adds nothing")
        // The strap cuts the same records at another place when it begins again.
        let shifted = try await beats([first, second, block(1_000, [[600], [600, 613], [640]])])
        XCTAssertEqual(shifted, whole + [[1_002, 640]])
    }

    /// Heart rate variability reads the beats in this order, so the beat of the older record comes first.
    func testBeatsAtTheEdgeStandInTheOrderOfTheHeart() async throws {
        let whole = try await beats([block(1_000, [[800], [600, 613]])])
        XCTAssertEqual(whole, [[1_000, 800], [1_000, 600], [1_001, 613]])
        let cut = try await beats([block(1_000, [[800]]), block(1_001, [[600, 613]])])
        XCTAssertEqual(cut, whole)
    }

    /// A record was lost on the way, so its block came again whole. The store is then as if it had come whole at once.
    func testABlockThatComesAgainWithTheLostRecordHasEachBeatOnceAndInOrder() async throws {
        let records = [[900], [900, 600], [600, 600, 900], [900, 900, 900], [600, 900], [900, 600], [900, 900], [600]]
        func cut(_ range: Range<Int>, without lost: Int? = nil) -> Streams {
            range.filter { $0 != lost }.reduce(into: Streams()) { all, place in
                let one = block(1_000 + place, [records[place]])
                all.gravity += one.gravity
                all.rr += one.rr
            }
        }
        let before = cut(0..<2), full = cut(2..<6), behind = cut(6..<8)
        let whole = try await beats([before, full, behind])
        XCTAssertEqual(whole.count, records.joined().count)
        for lost in 2..<6 {
            let short = cut(2..<6, without: lost)
            let again = try await beats([before, short, full, behind])
            XCTAssertEqual(again, whole, "\(lost)")
            // The block behind it was stored in the same sync, although the strap was not told about it.
            let later = try await beats([before, short, behind, full, behind])
            XCTAssertEqual(later, whole, "\(lost), with the block behind it")
        }
    }

    /// Neither copy was whole, and together they have every record. The later record came first, and one of its beats ended in the
    /// second of the other, with the same length.
    func testTwoShortCopiesThatTogetherAreWholeHaveEveryBeat() async throws {
        let early = block(1_000, [[600]]), late = block(1_001, [[600, 600]])
        let whole = try await beats([block(1_000, [[600], [600, 600]])])
        XCTAssertEqual(whole.count, 3)
        for copies in [[early, late], [late, early], [late, early, late, early]] {
            let stored = try await beats(copies)
            XCTAssertEqual(stored, whole)
        }
    }

    /// Some layouts of a WHOOP 4.0 have a heart rate and beats, and no movement.
    func testRecordsWithoutMovementAreToldByTheirHeartRate() async throws {
        func still(_ second: Int, _ records: [[Int]]) -> Streams {
            var streams = block(second, records)
            streams.gravity = []
            streams.hr = records.indices.map { HRSample(ts: second + $0, bpm: 60) }
            return streams
        }
        let whole = try await beats([still(1_000, [[600], [600, 613]])])
        XCTAssertEqual(whole, [[1_000, 600], [1_000, 600], [1_001, 613]])
        let first = still(1_000, [[600]]), second = still(1_001, [[600, 613]])
        let cut = try await beats([first, second]), again = try await beats([first, second, second, first])
        XCTAssertEqual(cut, whole)
        XCTAssertEqual(again, whole)
    }

    /// The phone heard the beat live and stored it before the block came. It is one beat all the same.
    func testABeatThatWasHeardLiveIsNotASecondOne() async throws {
        let store = try await WhoopStore.inMemory()
        let live = Streams(rr: [RRInterval(ts: 1_000, rrMs: 600, srcChannel: .whoop5Standard, transport: .standardHeartRate,
                                           recvMs: 1_000_500)])
        _ = try await store.insert(live, deviceId: strap, clock: .phoneReceipt)
        _ = try await store.insert(block(1_001, [[600, 613]]), deviceId: strap, clock: .strapClockRaw)
        let rows: [[Int]] = try await store.syncRead { db in
            try Row.fetchAll(db, sql: "SELECT ts, rrMs, srcChannel FROM rrInterval ORDER BY ts")
                .map { [$0["ts"], $0["rrMs"], $0["srcChannel"]] }
        }
        XCTAssertEqual(rows, [[1_000, 600, 5], [1_001, 613, 5]])
    }

    /// A plain strap says each beat once, and its readings are stored a few at a time. Where they are cut must change nothing,
    /// and neither must a phone that asks twice (strap-85).
    func testTheSameReadingsCutAnywhereAreTheSameBeats() async throws {
        // The first beat of a reading ends in the second of the reading before, which can have one of the same length there.
        let readings = (0..<12).map { (place: Int) -> StandardHRReading in
            StandardHRReading(recvMs: Int64(1_000_000 + place * 990), bpm: 100, rr: (place % 3 == 0 ? [600, 600] : [600, 610]) as [Int], contact: nil)
        }
        func batch(_ range: Range<Int>) -> Streams {
            StandardHRMapping.rows(of: Array(readings[range]), channel: nil, before: nil).streams
        }
        func beats(_ ranges: [Range<Int>]) async throws -> [[Int]] {
            let store = try await WhoopStore.inMemory()
            for range in ranges { _ = try await store.insert(batch(range), deviceId: strap, clock: .phoneReceipt) }
            return try await store.syncRead { db in
                try Row.fetchAll(db, sql: "SELECT ts, rrMs, seq FROM rrInterval ORDER BY ts, ord, rrMs, seq").map { [$0["ts"], $0["rrMs"], $0["seq"]] }
            }
        }
        let whole = try await beats([0..<12])
        XCTAssertEqual(whole.count, 24)
        for size in [1, 2, 5] {
            let cut = stride(from: 0, to: 12, by: size).map { $0..<min($0 + size, 12) }
            let once = try await beats(cut)
            XCTAssertEqual(once, whole, "\(size) at a time")
            let twice = try await beats(cut + cut + [3..<9])
            XCTAssertEqual(twice, whole, "asked for again, \(size) at a time")
        }
    }
}
