@testable import StrandAnalytics
import XCTest

/// Beats that were counted twice are seen where they came. An hour without beats does not make room for them.
final class RrCoverageWhereReadTests: XCTestCase {
    func testAHoleDoesNotHideACountTwice() {
        // Half an hour at 60 bpm, an hour of nothing, half an hour again. Once each beat, then each beat twice.
        let times = Array(0..<1_800) + Array(5_400..<7_200)
        XCTAssertEqual(HRVAnalyzer.rrCoverageWhereRead(tsSec: times, rrMs: times.map { _ in 1_000 }), 1, accuracy: 1e-9)
        let twice = times.flatMap { [$0, $0] }, beats = twice.map { _ in 1_000.0 }
        XCTAssertEqual(HRVAnalyzer.rrCoverage(tsSec: twice, rrMs: beats), 1, accuracy: 0.01, "over the whole time nothing shows")
        XCTAssertEqual(HRVAnalyzer.rrCoverageWhereRead(tsSec: twice, rrMs: beats), 2, accuracy: 0.01)
    }

    /// A strap that hands over ten beats every two minutes did not count them twice.
    func testShortStretchesAreNoCountTwice() {
        let times = (0..<100).flatMap { n in (0..<10).map { n * 120 + $0 } }
        XCTAssertEqual(HRVAnalyzer.rrCoverageWhereRead(tsSec: times, rrMs: times.map { _ in 1_000 }), 1, accuracy: 1e-9)
        XCTAssertEqual(HRVAnalyzer.rrCoverageWhereRead(tsSec: [5], rrMs: [900]), 0)
    }
}
