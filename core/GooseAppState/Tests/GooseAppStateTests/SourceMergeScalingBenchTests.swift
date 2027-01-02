import Foundation
import XCTest
import GooseAppState

/// `SourceMergePolicy` at 30 days (1x) and 240 days (8x) of five sources reporting eight metrics. The merge is one hash
/// pass and a sort of integer slot keys, so eight times the input must cost at most nine times the time.
final class SourceMergeScalingBenchTests: XCTestCase {
    /// The fastest of `batches` timings of `repeats` merges, in nanoseconds per merge.
    private func nanosPerMerge(_ samples: [MetricSample], repeats: Int, batches: Int = 25) -> Double {
        var best = UInt64.max
        var slots = 0
        for _ in 0..<batches {
            let begin = DispatchTime.now().uptimeNanoseconds
            for _ in 0..<repeats { slots &+= SourceMergePolicy.merge(samples).merged.count }
            best = min(best, DispatchTime.now().uptimeNanoseconds - begin)
        }
        XCTAssertGreaterThan(slots, 0)
        return Double(best) / Double(repeats)
    }

    func testEightTimesTheDaysCostsAtMostNineTimes() {
        let small = MergeFixture.dense(days: 30), large = MergeFixture.dense(days: 240)
        XCTAssertEqual(small.count, 1_200)
        XCTAssertEqual(large.count, 9_600)
        XCTAssertEqual(SourceMergePolicy.merge(small).merged.count, 270)
        XCTAssertEqual(SourceMergePolicy.merge(large).merged.count, 2_160)
        _ = nanosPerMerge(large, repeats: 2, batches: 3)
        let oneX = nanosPerMerge(small, repeats: 16)
        let eightX = nanosPerMerge(large, repeats: 2)
        let ratio = eightX / oneX
        print(String(format: "SOURCE_MERGE_SCALING swift 1x(30d)=%.1f us 8x(240d)=%.1f us ratio=%.2f", oneX / 1_000, eightX / 1_000, ratio))
        XCTAssertLessThanOrEqual(ratio, 9, "1x \(oneX) ns, 8x \(eightX) ns")
    }

    /// Negative control: the same harness reports a quadratic pass over the same inputs as far beyond nine times.
    func testTheHarnessSeesAQuadraticMerge() {
        func quadratic(_ samples: [MetricSample]) -> Int {
            var winners: [MetricSample] = []
            for sample in samples where !winners.contains(where: { SourceMergePolicy.compete($0, sample) }) { winners.append(sample) }
            return winners.count
        }
        func nanos(_ samples: [MetricSample]) -> Double {
            var best = UInt64.max
            for _ in 0..<3 {
                let begin = DispatchTime.now().uptimeNanoseconds
                XCTAssertGreaterThan(quadratic(samples), 0)
                best = min(best, DispatchTime.now().uptimeNanoseconds - begin)
            }
            return Double(best)
        }
        let ratio = nanos(MergeFixture.dense(days: 80)) / nanos(MergeFixture.dense(days: 10))
        print(String(format: "SOURCE_MERGE_SCALING swift quadratic-control ratio=%.2f", ratio))
        XCTAssertGreaterThan(ratio, 9)
    }
}
