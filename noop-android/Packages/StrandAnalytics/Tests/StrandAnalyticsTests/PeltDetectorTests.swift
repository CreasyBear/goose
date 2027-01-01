import Dispatch
import StrandAnalytics
import XCTest

final class PeltDetectorTests: XCTestCase {
    private let noise = [-0.5, 0.5, -0.25, 0.25, 0.0]

    func testStationarySeriesDoesNotBreak() {
        let series = (0..<120).map { 58 + noise[$0 % noise.count] }
        let result = PeltDetector.detect(series)
        XCTAssertEqual(result.changepointIndices, [])
        XCTAssertEqual(result.segments.map(\.count), [120])
    }

    func testDetectsTwelveMillisecondStepAndReportsSegmentStatistics() throws {
        let series = (0..<90).map { ($0 < 40 ? 58.0 : 70.0) + noise[$0 % noise.count] }
        let result = PeltDetector.detect(series)
        XCTAssertEqual(result.changepointIndices.count, 1)
        XCTAssertLessThanOrEqual(abs(try XCTUnwrap(result.changepointIndices.first) - 40), 1)
        XCTAssertEqual(result.segments.map(\.start), [0, 40])
        XCTAssertEqual(result.segments.map(\.end), [40, 90])
        XCTAssertEqual(result.segments.map(\.count), [40, 50])
        XCTAssertEqual(result.segments.map(\.mean), [58, 70])
        for segment in result.segments {
            XCTAssertEqual(segment.stdDev, 0.125.squareRoot(), accuracy: 1e-9)
        }
        XCTAssertGreaterThan(result.prunedCount, 0)
        XCTAssertGreaterThan(result.penalty, 0)

        let expensive = PeltDetector.detect(series, penalty: 4_000)
        XCTAssertEqual(expensive.changepointIndices, [])
        XCTAssertEqual(expensive.penalty, 4_000)
    }

    func testEmptyShortConstantAndNonfiniteSeriesAbstain() {
        let series = (0..<10).map(Double.init)
        let invalid: [[Double]] = [[], Array(series.dropLast()), Array(repeating: 58, count: 120),
                                   series + [.nan], series + [.infinity], series + [-.infinity]]
        for input in invalid {
            let result = PeltDetector.detect(input)
            XCTAssertTrue(result.changepointIndices.isEmpty)
            XCTAssertTrue(result.segments.isEmpty)
            XCTAssertEqual(result.penalty, 0)
            XCTAssertEqual(result.prunedCount, 0)
        }
        XCTAssertTrue(PeltDetector.detect(series, minSegmentLength: Int.max).segments.isEmpty)
        for penalty in [-1, .nan, .infinity] {
            XCTAssertTrue(PeltDetector.detect(series, penalty: penalty).segments.isEmpty)
        }
    }

    func testMinimumLengthAndPruningDelay() {
        let noiseless = Array(repeating: 58.0, count: 5) + Array(repeating: 70.0, count: 15)
        XCTAssertEqual(PeltDetector.detect(noiseless, minSegmentLength: 1).changepointIndices, [5])
        XCTAssertEqual(PeltDetector.detect(noiseless, minSegmentLength: 7).changepointIndices, [7])

        // At t=10 the split at 5 dominates start 0, but its successor at 10 cannot yet be used
        // at t=11, when the last observation makes the unsplit series optimal again.
        let twoBlocks = Array(repeating: 0.0, count: 5) + Array(repeating: 10.0, count: 5)
        XCTAssertEqual(PeltDetector.detect(twoBlocks, penalty: 100).changepointIndices, [5])
        XCTAssertEqual(PeltDetector.detect(twoBlocks + [-50], penalty: 100).changepointIndices, [])
    }

    func testPrunedSolutionMatchesUnprunedOptimalPartitioning() {
        var seed: UInt64 = 42
        for n in 10...48 {
            let series = (0..<n).map { i -> Double in
                seed = seed &* 6364136223846793005 &+ 1
                return Double(i / 8 % 3) * 1.5 + Double(seed >> 56) / 128
            }
            for minimum in [5, 7, 11] where n >= 2 * minimum {
                for penalty in [0, 0.7, 20] {
                    let result = PeltDetector.detect(series, penalty: penalty, minSegmentLength: minimum)
                    XCTAssertTrue(result.segments.allSatisfy { $0.count >= minimum })
                    let objective = result.segments.reduce(penalty * Double(result.changepointIndices.count)) {
                        $0 + directCost(series[$1.start..<$1.end])
                    }
                    XCTAssertEqual(objective, unprunedMinimum(series, minimum: minimum, penalty: penalty),
                                   accuracy: 1e-9, "n=\(n), minimum=\(minimum), penalty=\(penalty)")
                }
            }
        }
    }

    func testAlternatingMedianScaling() {
        func series(_ n: Int) -> [Double] {
            (0..<n).map { (58 + Double($0 / 16 % 2) * 12) + noise[$0 % noise.count] }
        }
        let small = series(256), large = series(2048)
        for input in [small, large] {
            let result = PeltDetector.detect(input)
            XCTAssertEqual(result.changepointIndices, Array(stride(from: 16, to: input.count, by: 16)))
            XCTAssertGreaterThan(result.prunedCount, input.count / 2)
        }

        let batch = 80
        func timed(_ input: [Double]) -> Double {
            let start = DispatchTime.now().uptimeNanoseconds
            var splits = 0
            for _ in 0..<batch { splits += PeltDetector.detect(input).changepointIndices.count }
            let elapsed = DispatchTime.now().uptimeNanoseconds - start
            XCTAssertEqual(splits, batch * (input.count / 16 - 1))
            return Double(elapsed) / Double(batch * 1_000)
        }
        var smallBest = Double.infinity, largeBest = Double.infinity
        for _ in 0..<7 {
            smallBest = min(smallBest, timed(small))
            largeBest = min(largeBest, timed(large))
        }
        let ratio = largeBest / smallBest
        print("PELT scaling: n=256 \(smallBest) us, n=2048 \(largeBest) us, ratio \(ratio)x")
        XCTAssertLessThanOrEqual(ratio, 9)
    }

    private func unprunedMinimum(_ series: [Double], minimum: Int, penalty: Double) -> Double {
        var best = Array(repeating: Double.infinity, count: series.count + 1)
        best[0] = -penalty
        for end in minimum...series.count {
            for start in 0...(end - minimum) where best[start].isFinite {
                best[end] = min(best[end], best[start] + directCost(series[start..<end]) + penalty)
            }
        }
        return best[series.count]
    }

    private func directCost(_ segment: ArraySlice<Double>) -> Double {
        let mean = segment.reduce(0, +) / Double(segment.count)
        return segment.reduce(0) { $0 + ($1 - mean) * ($1 - mean) }
    }
}
