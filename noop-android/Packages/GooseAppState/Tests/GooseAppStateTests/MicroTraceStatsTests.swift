import Foundation
import GooseAppState
import Testing

/// The R-R resampler and the full-trace facts moved out of SwiftUI (Gate 1 R3 P0-1). These pin what they answer,
/// including the `nil`s the views print as a dash.
struct MicroTraceStatsTests {
    private func trace(beats: [MicroRrBeat], gaps: [MicroSignalGap] = [], epochs: [MicroSleepEpoch] = []) -> MicroNightTrace {
        MicroNightTrace(title: "T", subtitle: "", windowStartSec: 0, windowDurationSec: 3_600, beats: beats, gaps: gaps,
                        epochs: epochs, hrPerMin: [], clearance: nil, summaryRmssdMs: nil, isDemo: false)
    }

    @Test func envelopeBucketsCarryTheRangeAndTheMeanOfEverySlice() {
        let run = (0..<10).map { MicroRrBeat(offsetSec: Double($0), rrMs: 1_000 + Double($0) * 10, deltaLogRr: 0) }
        let buckets = GooseSpacetimeMicroEngine.envelope(run, maxBuckets: 2)
        #expect(buckets.count == 2)
        #expect(buckets[0] == MicroEnvelopeBucket(startOffsetSec: 0, endOffsetSec: 4, lowMs: 1_000, highMs: 1_040,
                                                  meanMs: 1_020, count: 5))
        #expect(buckets[1].meanMs == 1_070 && buckets[1].midOffsetSec == 7)
        // Every beat is accounted for exactly once, and an empty run draws nothing.
        #expect(buckets.reduce(0) { $0 + $1.count } == run.count)
        #expect(GooseSpacetimeMicroEngine.envelope([], maxBuckets: 8).isEmpty)
        // The budget is a run's share of the points, never below the floor.
        #expect(GooseSpacetimeMicroEngine.envelopeBudget(runBeats: 50, totalBeats: 100, maxPoints: 360) == 180)
        #expect(GooseSpacetimeMicroEngine.envelopeBudget(runBeats: 1, totalBeats: 1_000, maxPoints: 360) == 4)
    }

    @Test func runsSplitAtEveryGapLongerThanTheThreshold() {
        let beats = [0.0, 1.0, 2.0, 6.0, 7.0].map { MicroRrBeat(offsetSec: $0, rrMs: 1_000, deltaLogRr: 0) }
        #expect(GooseSpacetimeMicroEngine.runs(beats).map(\.count) == [3, 2])
        #expect(GooseSpacetimeMicroEngine.runs([]).isEmpty)
    }

    @Test func summaryIsTakenOverEveryBeatAndAbstainsWhereThereIsNoData() {
        let beats = (0..<4).map { MicroRrBeat(offsetSec: Double($0) * 10, rrMs: $0 % 2 == 0 ? 1_000 : 1_200, deltaLogRr: 0) }
        let epochs = [MicroSleepEpoch(offsetSec: 0, durationSec: 15, stage: .deep),
                      MicroSleepEpoch(offsetSec: 15, durationSec: 30, stage: .rem)]
        let facts = GooseSpacetimeMicroEngine.summary(of: trace(beats: beats, gaps: [MicroSignalGap(startOffsetSec: 100, endOffsetSec: 400)],
                                                                epochs: epochs))
        #expect(facts.meanRrMs == 1_100)
        #expect(facts.lowHeartRateBpm == 50 && facts.highHeartRateBpm == 60)
        #expect(facts.deepShare == 0.5 && facts.remShare == 0.5)
        #expect(facts.gapCount == 1 && facts.totalGapSec == 300)

        // Negative control: an empty hour has no mean, no range and no stage share — never a 0.
        let empty = GooseSpacetimeMicroEngine.summary(of: trace(beats: []))
        #expect(empty.meanRrMs == nil && empty.lowHeartRateBpm == nil && empty.deepShare == nil)
        #expect(empty.coverageFraction == 0)
        // An unstaged hour reports no share rather than 0 %.
        let unstaged = GooseSpacetimeMicroEngine.summary(of: trace(beats: beats))
        #expect(unstaged.deepShare == nil && unstaged.remShare == nil)
    }
}
