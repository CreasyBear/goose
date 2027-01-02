#if canImport(Compression)
import XCTest
import WhoopProtocol
@testable import WhoopStore

final class RawOutboxTests: XCTestCase {
    private let frames: [[UInt8]] = [
        [0xAA, 0x18, 0x00, 0xFF, 0x28, 0x02, 0x0F, 0x01, 0x02, 0x03],
        [0xAA, 0x0C, 0x00, 0xFC, 0x24, 0x24, 0x03, 0x0A],
        [],                                   // empty frame must survive the round-trip
    ]
    private func meta(_ id: String, capturedAt: Int = 5000, synced: Bool = false) -> RawBatchMeta {
        RawBatchMeta(batchId: id, deviceId: "dev1",
                     clockRef: ClockRef(device: 31538447, wall: 1736365593),
                     capturedAt: capturedAt, startTs: 1736365593, endTs: 1736365600,
                     frameCount: frames.count, byteSize: frames.reduce(0) { $0 + $1.count })
    }

    func testEnqueueThenRawFramesRoundTrips() async throws {
        let store = try await WhoopStore.inMemory()
        try await store.upsertDevice(id: "dev1", mac: nil, name: nil)
        try await store.enqueueRawBatch(meta("b1"), frames: frames)
        let got = try await store.rawFrames(batchId: "b1")
        XCTAssertEqual(got, frames)
    }

    func testABatchWithADamagedLengthSaysThatFramesAreMissing() {
        var runaway = [UInt8](WhoopStore.packFrames(frames))
        runaway[4 + 4 + frames[0].count] = 0xFF             // the second frame now claims to run past the end
        let cut = WhoopStore.unpackCounting(Data(runaway))
        XCTAssertEqual(cut.frames, [frames[0]])
        XCTAssertEqual(cut.missing, 2)

        var wrongCount = [UInt8](WhoopStore.packFrames(frames))
        wrongCount[3] = 0x7F                                // two thousand million frames
        let whole = WhoopStore.unpackCounting(Data(wrongCount))
        XCTAssertEqual(whole.frames, frames)
        XCTAssertEqual(whole.missing, 1, "something is wrong, and nothing says how much")

        XCTAssertEqual(WhoopStore.unpackCounting(WhoopStore.packFrames(frames)).missing, 0)
    }

    func testRawFramesUnknownBatchIsEmpty() async throws {
        let store = try await WhoopStore.inMemory()
        let got = try await store.rawFrames(batchId: "nope")
        XCTAssertEqual(got, [])
    }

    func testPendingExcludesSyncedAndRespectsLimitAndOrder() async throws {
        let store = try await WhoopStore.inMemory()
        try await store.upsertDevice(id: "dev1", mac: nil, name: nil)
        try await store.enqueueRawBatch(meta("old", capturedAt: 100), frames: frames)
        try await store.enqueueRawBatch(meta("mid", capturedAt: 200), frames: frames)
        try await store.enqueueRawBatch(meta("new", capturedAt: 300), frames: frames)
        try await store.markRawBatchSynced(batchId: "mid", at: 999)

        let pending = try await store.pendingRawBatches(limit: 10)
        XCTAssertEqual(pending.map { $0.batchId }, ["old", "new"])   // mid synced; oldest first

        let limited = try await store.pendingRawBatches(limit: 1)
        XCTAssertEqual(limited.map { $0.batchId }, ["old"])
    }

    func testMetaRoundTripsThroughPending() async throws {
        let store = try await WhoopStore.inMemory()
        try await store.upsertDevice(id: "dev1", mac: nil, name: nil)
        let m = meta("b1")
        try await store.enqueueRawBatch(m, frames: frames)
        let pending = try await store.pendingRawBatches(limit: 10)
        XCTAssertEqual(pending.count, 1)
        XCTAssertEqual(pending[0], m)
    }

    func testRoundTripLargeBatch() async throws {
        let store = try await WhoopStore.inMemory()
        try await store.upsertDevice(id: "dev1", mac: nil, name: nil)
        // 200 frames x 24 bytes → packed >> (byteSize + 256) hint; exercises the truncation path.
        let manyFrames = (0..<200).map { i in [UInt8](repeating: UInt8(i & 0xFF), count: 24) }
        let byteSize = manyFrames.reduce(0) { $0 + $1.count }
        let m = RawBatchMeta(batchId: "big", deviceId: "dev1",
                             clockRef: ClockRef(device: 0, wall: 0),
                             capturedAt: 1, startTs: 0, endTs: 0,
                             frameCount: manyFrames.count, byteSize: byteSize)
        try await store.enqueueRawBatch(m, frames: manyFrames)
        let gotLarge = try await store.rawFrames(batchId: "big")
        XCTAssertEqual(gotLarge, manyFrames)
    }

    func testRoundTripHighlyCompressibleBatch() async throws {
        let store = try await WhoopStore.inMemory()
        try await store.upsertDevice(id: "dev1", mac: nil, name: nil)
        // All-zero frames compress to a tiny blob but decompress LARGE — the worst case for
        // any fixed-size decode buffer heuristic.
        let zeros = (0..<300).map { _ in [UInt8](repeating: 0, count: 64) }
        let byteSize = zeros.reduce(0) { $0 + $1.count }
        let m = RawBatchMeta(batchId: "z", deviceId: "dev1",
                             clockRef: ClockRef(device: 0, wall: 0),
                             capturedAt: 1, startTs: 0, endTs: 0,
                             frameCount: zeros.count, byteSize: byteSize)
        try await store.enqueueRawBatch(m, frames: zeros)
        let gotZeros = try await store.rawFrames(batchId: "z")
        XCTAssertEqual(gotZeros, zeros)
    }

    func testPruneRawChunksEvictDeletesBeyondMaxSQLiteVariables() async throws {
        let store = try await WhoopStore.inMemory()
        try await store.upsertDevice(id: "dev1", mac: nil, name: nil)
        let smallFrame: [[UInt8]] = [[0xAA, 0x01]]
        let total = 1_200
        for i in 0..<total {
            let m = RawBatchMeta(batchId: "b-\(i)", deviceId: "dev1",
                                 clockRef: ClockRef(device: i, wall: 1_700_000_000 + i),
                                 capturedAt: 1_700_000_000 + i,
                                 startTs: 1_700_000_000 + i, endTs: 1_700_000_001 + i,
                                 frameCount: 1, byteSize: 100)
            try await store.enqueueRawBatch(m, frames: smallFrame)
        }
        // Keep only the newest 50 batches (5_000 bytes) -> evicts 1_150 (> SQLite 999 variable limit).
        let pruned = try await store.pruneRaw(now: 1_700_002_000, keepWindowSeconds: 86_400, maxUnsyncedBytes: 5_000)
        XCTAssertEqual(pruned, 1_150)
        let remaining = try await store.allBatchIdsForTest()
        XCTAssertEqual(remaining.count, 50)
        XCTAssertEqual(remaining.first, "b-1150")
    }
}
#endif
