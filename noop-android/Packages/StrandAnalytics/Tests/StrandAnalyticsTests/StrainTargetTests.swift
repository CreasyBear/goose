import XCTest
@testable import StrandAnalytics

final class StrainTargetTests: XCTestCase {
    /// One target for each colour, and no strain between two of them.
    func testTheTargetFollowsTheColourOfTheRecovery() {
        let below = StrainTarget(recovery: RecoveryScorer.bandYellowFrom - 0.1), middle = StrainTarget(recovery: RecoveryScorer.bandYellowFrom)
        let high = StrainTarget(recovery: RecoveryScorer.bandGreenFrom)
        XCTAssertEqual([below.low, below.high, middle.low, middle.high, high.low, high.high], [0, 10, 10, 14, 14, 18])
    }
}
