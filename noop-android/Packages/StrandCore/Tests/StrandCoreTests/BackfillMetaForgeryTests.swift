import XCTest
import StrandCore
import WhoopProtocol
import WhoopStore

/// Scenario "Zustandstreibende Tore fordern das volle Urteil / Verlaufs-Metadaten können nicht
/// gefälscht werden", end to end through the offload state machine (E3): parser → history-metadata
/// classifier → trim acknowledgement.
///
/// This is the P0 path of the whole change. A HISTORY_END the app acts on advances the trim cursor and
/// acknowledges the strap, which frees the records it just sent. A frame that only LOOKS like one —
/// a wrong header checksum, a declared length under the family minimum, a cut-off CRC32 trailer —
/// must therefore reach neither the acknowledgement nor the chunk boundary.
///
/// Corrupted envelopes must not acknowledge, and intact short ENDs must bank rows without trimming.
final class BackfillMetaForgeryTests: XCTestCase {

    private final class NoopStore: BackfillStoreWriting {
        var bankedBpm: [Int] = []
        var trimWrites: [Int] = []

        @discardableResult
        func insert(_ streams: Streams, deviceId: String, clock: WriteClock) async throws
            -> (hr: Int, rr: Int, events: Int, battery: Int,
                spo2: Int, skinTemp: Int, resp: Int, gravity: Int) {
            bankedBpm.append(contentsOf: streams.hr.map(\.bpm))
            return (streams.hr.count, streams.rr.count, 0, 0,
             streams.spo2.count, streams.skinTemp.count, streams.resp.count, streams.gravity.count)
        }
        #if canImport(Compression)
        func enqueueRawBatch(_ meta: RawBatchMeta, frames: [[UInt8]]) async throws {}
        #endif
        func setCursor(_ name: String, _ value: Int) async throws { trimWrites.append(value) }
        func cursor(_ name: String) async throws -> Int? { nil }
    }

    private func le32(_ v: UInt32) -> [UInt8] {
        [UInt8(v & 0xFF), UInt8((v >> 8) & 0xFF), UInt8((v >> 16) & 0xFF), UInt8((v >> 24) & 0xFF)]
    }

    /// A protocol-correct WHOOP 4.0 HISTORY_END (METADATA, meta_type 2) carrying unix + trim cursor.
    private func historyEndFrame(tokenBytes: Int = 8) -> [UInt8] {
        let token = le32(70_476) + [1, 2, 3, 4]
        return frameFromPayload(le32(1_700_000_000) + [0, 0] + le32(0) + Array(token.prefix(tokenBytes)),
                                type: 49, seq: 0, cmd: 2)
    }

    private func whoop5End(token: [UInt8], tokenBytes: Int) -> [UInt8] {
        let inner = [UInt8(49), 0, 2] + le32(1_760_000_000) + [UInt8](repeating: 0, count: 6)
            + Array(token.prefix(tokenBytes))
        let header: [UInt8] = [0xAA, 1, UInt8(inner.count + 4), 0, 1, 0]
        let crc = crc16Modbus(header)
        return header + [UInt8(truncatingIfNeeded: crc), UInt8(crc >> 8)] + inner + le32(crc32(inner))
    }

    /// Collects every trim acknowledgement the Backfiller issues. `@MainActor` because `Backfiller` is.
    @MainActor private func makeBackfiller(_ acks: @escaping (UInt32) -> Void) -> Backfiller {
        Backfiller(store: NoopStore(), deviceId: "test", ackTrim: { trim, _ in acks(trim) })
    }

    // MARK: - control: the intact frame does acknowledge

    @MainActor func testAnIntactHistoryEndAcknowledgesTheTrim() async {
        var acked: [UInt32] = []
        let backfiller = makeBackfiller { acked.append($0) }
        backfiller.begin(family: .whoop4)
        await backfiller.ingest(historyEndFrame())
        XCTAssertEqual(acked, [70_476], "control: a real HISTORY_END must still advance the offload")
    }

    // MARK: - a forged or damaged HISTORY_END acknowledges nothing

    @MainActor func testAHistoryEndWithABrokenHeaderChecksumAcknowledgesNothing() async {
        var frame = historyEndFrame()
        frame[3] ^= 0xFF                                   // CRC-8 over the length field only
        let parsed = parseFrame(frame, family: .whoop4)
        XCTAssertEqual(parsed.crcOK, true, "precondition: the payload CRC32 still verifies")
        XCTAssertEqual(parsed.parsed["meta_type"], .string("HISTORY_END(2)"),
                       "precondition: it still decodes as a history end")
        XCTAssertEqual(parsed.parsed["trim_cursor"]?.intValue, 70_476,
                       "precondition: the trim cursor it carries is readable")

        var acked: [UInt32] = []
        let backfiller = makeBackfiller { acked.append($0) }
        backfiller.begin(family: .whoop4)
        await backfiller.ingest(frame)
        XCTAssertTrue(acked.isEmpty,
                      "acking on this frame frees records the strap would then delete, got \(acked)")
    }

    @MainActor func testAHistoryEndWithADeclaredLengthBelowTheMinimumAcknowledgesNothing() async {
        var frame = historyEndFrame()
        frame[1] = 6; frame[2] = 0                         // declared 6 → total 10, under the 11-byte floor
        frame[3] = crc8(frame, 1, 3)                       // with a CORRECT checksum for that word
        XCTAssertEqual(parseFrame(frame, family: .whoop4).rejectReason, .belowMinimumLength)

        var acked: [UInt32] = []
        let backfiller = makeBackfiller { acked.append($0) }
        backfiller.begin(family: .whoop4)
        await backfiller.ingest(frame)
        XCTAssertTrue(acked.isEmpty, "got \(acked)")
    }

    @MainActor func testAHistoryEndWithATruncatedTrailerAcknowledgesNothing() async {
        let frame = Array(historyEndFrame().dropLast(2))
        let parsed = parseFrame(frame, family: .whoop4)
        XCTAssertEqual(parsed.rejectReason, .lengthMismatch)
        XCTAssertEqual(parsed.parsed["meta_type"], .string("HISTORY_END(2)"),
                       "precondition: without the gate this frame WOULD read as a history end")

        var acked: [UInt32] = []
        let backfiller = makeBackfiller { acked.append($0) }
        backfiller.begin(family: .whoop4)
        await backfiller.ingest(frame)
        XCTAssertTrue(acked.isEmpty, "got \(acked)")
    }

    @MainActor func testAHistoryEndWithTrailingBytesAcknowledgesNothing() async {
        let frame = historyEndFrame() + [0x00, 0x00]
        XCTAssertEqual(parseFrame(frame, family: .whoop4).rejectReason, .lengthMismatch)

        var acked: [UInt32] = []
        let backfiller = makeBackfiller { acked.append($0) }
        backfiller.begin(family: .whoop4)
        await backfiller.ingest(frame)
        XCTAssertTrue(acked.isEmpty, "got \(acked)")
    }

    /// The other half of the forgery: HISTORY_COMPLETE ends the whole offload. A damaged one must not
    /// close a session that is still mid-flight.
    @MainActor func testADamagedHistoryCompleteDoesNotEndTheOffload() async {
        var complete = frameFromPayload([], type: 49, seq: 0, cmd: 3)
        complete[3] ^= 0xFF
        XCTAssertEqual(parseFrame(complete, family: .whoop4).parsed["meta_type"],
                       .string("HISTORY_COMPLETE(3)"), "precondition: it still decodes as complete")

        let backfiller = makeBackfiller { _ in }
        backfiller.begin(family: .whoop4)
        XCTAssertTrue(backfiller.isBackfilling, "precondition: the session is open")
        await backfiller.ingest(complete)
        XCTAssertTrue(backfiller.isBackfilling, "a damaged HISTORY_COMPLETE must not close the session")

        // Control: the same frame INTACT does close it, so the gate is what made the difference.
        let control = makeBackfiller { _ in }
        control.begin(family: .whoop4)
        await control.ingest(frameFromPayload([], type: 49, seq: 0, cmd: 3))
        XCTAssertFalse(control.isBackfilling)
    }

    @MainActor func testWhoop4NeedsEightTokenBytesBeforeItsCrc() {
        for width in 4...7 {
            let short = historyEndFrame(tokenBytes: width)
            XCTAssertTrue(verifyFrame(short).ok)
            XCTAssertNil(Backfiller.endData(from: short, family: .whoop4))
        }
        let full = historyEndFrame()
        XCTAssertEqual(full.count, 29)
        XCTAssertEqual(Backfiller.endData(from: full, family: .whoop4), le32(70_476) + [1, 2, 3, 4])
    }

    @MainActor func testShortWhoop5EndsBankRowsBeforeTheNextStartWithoutTrimming() async {
        let token: [UInt8] = [0x18, 0xD2, 0, 0, 0x89, 0xab, 0xcd, 0xef]
        let full = whoop5End(token: token, tokenBytes: 8)
        XCTAssertEqual(full.count, 33)
        XCTAssertTrue(verifyFrame(full, family: .whoop5).ok)
        XCTAssertEqual(Backfiller.endData(from: full, family: .whoop5), token)

        let store = NoopStore()
        var acks: [[UInt8]] = []
        let backfiller = Backfiller(store: store, deviceId: "test", ackTrim: { _, bytes in acks.append(bytes) })
        let start = puffinCommandFrame(cmd: 1, seq: 1, type: 49)
        for width in 0...7 {
            backfiller.begin(family: .whoop5)
            var payload = [UInt8](repeating: 0, count: 21)
            payload.replaceSubrange(4..<8, with: le32(1_760_000_010 + UInt32(width)))
            payload[11] = UInt8(60 + width)
            await backfiller.ingest(puffinCommandFrame(cmd: 0, seq: 18, payload: payload, type: 47))

            let short = whoop5End(token: token, tokenBytes: width)
            XCTAssertEqual(short.count, 25 + width)
            XCTAssertTrue(verifyFrame(short, family: .whoop5).ok)
            XCTAssertNil(Backfiller.endData(from: short, family: .whoop5))
            await backfiller.ingest(short)
            await backfiller.ingest(start)
            XCTAssertEqual(store.bankedBpm, Array(60...(60 + width)))

            await backfiller.ingest(full)
            XCTAssertTrue(acks.isEmpty)
            XCTAssertTrue(store.trimWrites.isEmpty)
            XCTAssertFalse(backfiller.persistStalled)
        }
        backfiller.begin(family: .whoop5)
        await backfiller.ingest(full)
        XCTAssertEqual(acks, [token])
        XCTAssertEqual(store.trimWrites, [53_784])
    }
}
