import XCTest
import StrandAnalytics
import StrandCore
import WhoopStore

/// The core's dependency set links and runs: a store opens and migrates and an analytics call answers.
/// On Android this is the first thing that breaks when a dependency stops building there.
final class StrandCoreLinkTests: XCTestCase {
    func testStoreMigratesAndAnalyticsAnswersThroughTheCore() async throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: dir) }

        _ = try await WhoopStore(path: dir.appendingPathComponent("core.sqlite").path)
        XCTAssertEqual(RecoveryScorer.band(Optional(80.0)), .green)
    }

    func testAnalysisProgressEstimatesOnlyFromObservedNonReusedDaysAndMonotonicUptime() {
        let baseDate = Date(timeIntervalSince1970: 1_700_000_000)
        // 5 completed days where 3 were reused leaves only 2 observed non-reused days (< minDaysForEstimate = 3): withheld.
        let sparseMixed = AnalysisProgress(
            stage: .scanning,
            completedDays: 5,
            reusedDays: 3,
            totalDays: 21,
            startedAt: baseDate,
            lastStepAt: baseDate.addingTimeInterval(30),
            startedUptime: 100
        )
        XCTAssertEqual(sparseMixed.nonReusedCompletedDays, 2)
        XCTAssertNil(sparseMixed.estimatedSecondsRemaining(now: baseDate.addingTimeInterval(30), nowUptime: 130))

        // 6 completed days where 3 were reused => 3 observed non-reused days over 45s monotonic uptime (15s/day),
        // 15 remaining days => 225s (never 45/6 * 15 = 112.5s), and wall-clock jumps in `now` do not alter elapsed.
        let steadyMixed = AnalysisProgress(
            stage: .scanning,
            completedDays: 6,
            reusedDays: 3,
            totalDays: 21,
            startedAt: baseDate,
            lastStepAt: baseDate.addingTimeInterval(45),
            startedUptime: 100
        )
        XCTAssertEqual(steadyMixed.nonReusedCompletedDays, 3)
        XCTAssertEqual(
            steadyMixed.estimatedSecondsRemaining(now: baseDate.addingTimeInterval(45), nowUptime: 145),
            225.0
        )
        XCTAssertEqual(
            steadyMixed.estimatedSecondsRemaining(now: baseDate.addingTimeInterval(7_200), nowUptime: 145),
            225.0
        )
        XCTAssertEqual(
            steadyMixed.estimatedSecondsRemaining(now: baseDate.addingTimeInterval(-7_200), nowUptime: 145),
            225.0
        )
        // `lastStepAt` freshness remains independent of the scan's monotonic elapsed estimate.
        XCTAssertFalse(steadyMixed.looksStalled(now: baseDate.addingTimeInterval(100)))
        XCTAssertTrue(steadyMixed.looksStalled(now: baseDate.addingTimeInterval(45 + AnalysisProgress.stallSeconds)))
    }

    func testReadSpanUsesCapturedCivilDateAndZoneAcrossMidnightAndDST() throws {
        let sydney = try XCTUnwrap(TimeZone(identifier: "Australia/Sydney"))
        // Frozen captured session date across Sydney spring-forward DST (2026-10-04) and fall-back DST (2026-04-05).
        for capturedToday in ["2026-10-10", "2026-04-10"] {
            let chunk1 = try XCTUnwrap(
                DailyAnalysis.readSpan(from: 27, to: 21, today: capturedToday, zone: sydney)
            )
            let chunk2 = try XCTUnwrap(
                DailyAnalysis.readSpan(from: 34, to: 28, today: capturedToday, zone: sydney)
            )
            // Adjacent rebuild windows meet exactly at the lookback-shifted midnight boundary with zero gap or overlap.
            XCTAssertEqual(chunk2.upperBound, chunk1.lowerBound)
            XCTAssertNil(DailyAnalysis.readSpan(from: 20, to: 0, today: capturedToday, zone: sydney))
        }
    }
}
