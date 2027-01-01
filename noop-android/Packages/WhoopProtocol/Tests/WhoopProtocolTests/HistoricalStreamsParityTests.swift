import XCTest
@testable import WhoopProtocol

final class HistoricalStreamsParityTests: XCTestCase {
    private let deviceClockRef = 31_538_447
    private let wallClockRef = 1_736_365_593

    private struct FrameEntry: Decodable { let hex: String }
    private struct HRGold: Decodable, Equatable { let ts: Int; let bpm: Int }
    private struct RRGold: Decodable, Equatable { let ts: Int; let rr_ms: Int }
    private struct HistGold: Decodable { let hr: [HRGold]; let rr: [RRGold] }

    private func resourceURL(_ name: String, _ ext: String) throws -> URL {
        try XCTUnwrap(Bundle.module.url(forResource: name, withExtension: ext),
                      "missing \(name).\(ext) — run scripts/gen_golden.py (Phase F3)")
    }
    private func bytes(_ s: String) -> [UInt8] {
        var out = [UInt8](); out.reserveCapacity(s.count / 2); var i = s.startIndex
        while i < s.endIndex { let j = s.index(i, offsetBy: 2)
            out.append(UInt8(s[i..<j], radix: 16)!); i = j }
        return out
    }
    func testSwiftHistoricalMatchesPythonGolden() throws {
        let frames = try JSONDecoder().decode(
            [FrameEntry].self, from: Data(contentsOf: resourceURL("historical_frames", "json")))
        let gold = try JSONDecoder().decode(
            HistGold.self, from: Data(contentsOf: resourceURL("historical_golden", "json")))
        let parsed = frames.map { parseFrame(bytes($0.hex)) }
        let streams = extractHistoricalStreams(parsed,
                        deviceClockRef: deviceClockRef, wallClockRef: wallClockRef)
        // The golden covers measurement values; mapping the strap clock to wall time also marks each row.
        XCTAssertEqual(streams.hr, gold.hr.map {
            HRSample(ts: $0.ts, bpm: $0.bpm, clockAdjusted: true)
        })
        XCTAssertEqual(streams.rr, gold.rr.map {
            RRInterval(ts: $0.ts, rrMs: $0.rr_ms, transport: .whoopHistorical, clockAdjusted: true)
        })
        XCTAssertGreaterThan(streams.hr.count, 0)
    }

    func testEqualClockReferencesLeaveHistoricalRowsUnadjusted() {
        let frame = ParsedFrame(
            ok: true, typeName: "REALTIME_RAW_DATA", seq: nil, cmdName: nil, crcOK: true,
            lenBytes: 0, rawHex: "", fields: [],
            parsed: ["timestamp": .int(wallClockRef), "heart_rate": .int(60), "rr_intervals": .intArray([1_000])]
        )
        let streams = extractHistoricalStreams([frame], deviceClockRef: wallClockRef, wallClockRef: wallClockRef,
                                               wallNow: wallClockRef)

        XCTAssertEqual(streams.hr, [HRSample(ts: wallClockRef, bpm: 60, clockAdjusted: false)])
        XCTAssertEqual(streams.rr, [
            RRInterval(ts: wallClockRef, rrMs: 1_000, transport: .whoopHistorical, clockAdjusted: false)
        ])
    }
}
