import XCTest
@testable import StrandAnalytics
import WhoopStore

final class AnalyticsEngineRestTraceContractTests: XCTestCase {
    private let day = "2025-06-10"

    private func analyze(stage: String, efficiency: Double) -> (AnalyticsEngine.DayResult, [String]) {
        let start = AnalyticsEngine.dayStartUtcSeconds(day) + 3_600
        let end = start + 1_800
        let provided = SleepSession(
            start: start,
            end: end,
            efficiency: efficiency,
            stages: [StageSegment(start: start, end: end, stage: stage)],
            restingHR: nil,
            avgHRV: nil
        )
        var lines: [String] = []
        let result = AnalyticsEngine.analyzeDay(
            day: day,
            profile: UserProfile(),
            providedSleep: [provided],
            traceSink: { lines.append($0) }
        )
        return (result, lines)
    }

    func testWakeOnlySessionOmitsRestScoreAndRestTrace() {
        let result = analyze(stage: "wake", efficiency: 0.0)
        XCTAssertNil(result.0.restScore)
        XCTAssertEqual(result.1.filter { $0.hasPrefix("rest ") }, [])
        // A caller that names no method is staged with v2, since v1 is gone. The line says which it was.
        XCTAssertTrue(result.1.contains(
            "sleep-motion day=2025-06-10 grav=0 hr=0 sparse=false stager=V2 family=whoop5"
        ), "non-Rest diagnostics must remain available when Rest is absent")
    }

    func testPositiveSleepKeepsExactRestTrace() {
        let result = analyze(stage: "light", efficiency: 1.0)
        XCTAssertEqual(result.0.restScore, 28.13)
        XCTAssertEqual(result.1.filter { $0.hasPrefix("rest ") }, [
            "rest composite=28.13 dur=0.06*wDur=0.5 eff=1.0*wEff=0.2 "
                + "restor=0.0*wRestor=0.2 deepFactor=0.5 consist=0.5*wConsist=0.1 "
                + "group=1 groupInBedMin=30",
        ])
    }

    func testDailyCompositePreservesNilDeepMinWithoutDeepPenalty() {
        let withDeepZero = DailyMetric(day: day, totalSleepMin: 480, efficiency: 0.9,
                                       deepMin: 0, remMin: 120, lightMin: 360,
                                       disturbances: nil, restingHr: 50, avgHrv: 60,
                                       recovery: nil, strain: nil, exerciseCount: nil)
        let withDeepNil = DailyMetric(day: day, totalSleepMin: 480, efficiency: 0.9,
                                      deepMin: nil, remMin: 120, lightMin: nil,
                                      disturbances: nil, restingHr: 50, avgHrv: 60,
                                      recovery: nil, strain: nil, exerciseCount: nil)
        let inputs = AnalyticsEngine.Rest.Inputs(needHours: 8.0, consistency: 0.8)
        let scoreNil = AnalyticsEngine.Rest.composite(daily: withDeepNil, inputs: inputs)
        let scoreZero = AnalyticsEngine.Rest.composite(daily: withDeepZero, inputs: inputs)
        let expectedNil = AnalyticsEngine.Rest.composite(
            tstSeconds: 480 * 60, inBedSeconds: (480 * 60) / 0.9, efficiency: 0.9,
            restorativeSeconds: 120 * 60, needHours: 8.0, consistency: 0.8, deepSeconds: nil
        )
        XCTAssertEqual(scoreNil, expectedNil)
        XCTAssertEqual(scoreNil ?? 0, (scoreZero ?? 0) + 5.0, accuracy: 0.01)
    }
}
