import XCTest
@testable import StrandAnalytics
import WhoopProtocol
import WhoopStore

/// The 0x6A `breath` channel is stored as INSTRUMENTATION: a real row in `respSample`, under the ring's
/// own deviceId, that no scored path may read. The stager reads no respiration rows at all
/// (`SleepStagerV2RespIsInertTests`); this pins the refusal at the door.
final class OuraRespScoringExclusionTests: XCTestCase {

    private let ring = "oura-2H3B2405003655"

    // MARK: - fixtures

    /// What a real night of 0x6A looks like once persisted: one row per ~296 s window, milli-bpm,
    /// values drifting over the observed 13–16 bpm band.
    private func ringRespRows(start: Int, durationS: Int) -> [RespSample] {
        stride(from: 0, to: durationS, by: 296).map { i -> RespSample in
            let byte = 112 + (i / 296) % 12                       // 14.000 … 15.375 bpm, in 0.125 steps
            return RespSample(ts: start + i, raw: byte * 125, unit: OuraRespScale.unitTag)
        }
    }

    // MARK: - The refusal

    /// The guarantee, stated where the stager can see it: the rows never arrive.
    func testRingRespirationNeverReachesTheStager() {
        let start = 1_754_000_000
        let rows = ringRespRows(start: start, durationS: 8 * 3_600)
        XCTAssertFalse(rows.isEmpty, "fixture sanity: a night of 0x6A is ~100 rows")
        XCTAssertTrue(OuraRespScale.forScoring(rows, deviceId: ring).isEmpty)
    }

}
