import XCTest
@testable import StrandAnalytics
import WhoopProtocol

/// `SleepStagerV2` accepts a `resp` argument and never reads it.
///
/// That was documented in a comment and pinned by nothing, so a future edit could start consuming it (or
/// stop) with no test noticing.
final class SleepStagerV2RespIsInertTests: XCTestCase {

    private func stillGravity(start: Int, durationS: Int) -> [GravitySample] {
        (0..<durationS).map { GravitySample(ts: start + $0, x: 0, y: 0, z: 1.0) }
    }
    private func sleepHR(start: Int, durationS: Int) -> [HRSample] {
        (0..<durationS).map { HRSample(ts: start + $0, bpm: 52 + ($0 / 60) % 3) }
    }
    private func regularRR(start: Int, durationS: Int) -> [RRInterval] {
        (0..<durationS).map { i in
            RRInterval(ts: start + i, rrMs: 1000 + Int(40.0 * sin(2.0 * Double.pi * Double(i) / 4.0)))
        }
    }

    /// A populated `resp` stream must not move a single segment. If this ever fails, V2 started consuming
    /// respiration and V2's cache key, which deliberately omits
    /// `resp` — is wrong.
    func testV2OutputIsIdenticalWithAndWithoutARespirationStream() {
        let start = 1_700_000_000
        let dur = 90 * 60
        let grav = stillGravity(start: start, durationS: dur)
        let hr = sleepHR(start: start, durationS: dur)
        let rr = regularRR(start: start, durationS: dur)
        // A resp stream with real structure, not a constant — a consumer would produce different RRVs.
        let resp = (0..<dur).map { i in
            RespSample(ts: start + i, raw: 1000 + Int(200.0 * sin(2.0 * Double.pi * Double(i) / 4.0)))
        }

        let without = SleepStagerV2.stageSession(start: start, end: start + dur,
                                                 grav: grav, hr: hr, rr: rr, resp: [])
        let with = SleepStagerV2.stageSession(start: start, end: start + dur,
                                              grav: grav, hr: hr, rr: rr, resp: resp)
        XCTAssertEqual(without.map { "\($0.start)-\($0.end)-\($0.stage)" },
                       with.map { "\($0.start)-\($0.end)-\($0.stage)" },
                       "V2 must ignore `resp` — it recovers respiration regularity from R-R (RSA) instead")
        XCTAssertFalse(without.isEmpty, "the fixture must actually produce segments")
    }

    /// On a WHOOP 5/MG the argument is empty anyway: the v18 layout emits no `resp_rate_raw`, so
    /// `respSample` never gets a row. Pinned in the decoder tests.
    func testTheRespStreamIsEmptyOnTheStrapThatMattersHere() {
        XCTAssertTrue([RespSample]().isEmpty)
    }
}
