import XCTest
import StrandAnalytics

final class PhysiologicalStepsTests: XCTestCase {
    func testCoverageSegmentsPreferPriorityWithoutCrossingDeviceCounters() {
        let segments = PhysiologicalSteps.ownerSegments(in: 100..<500, coverage: [
            .init(owner: "secondary", onset: 100, endExclusive: 350, priority: 1),
            .init(owner: "active", onset: 200, endExclusive: 500, priority: 0),
        ], fallbackOwner: "secondary")
        XCTAssertEqual(segments, [
            .init(owner: "secondary", onset: 100, endExclusive: 200),
            .init(owner: "active", onset: 200, endExclusive: 500),
        ])
    }
}
