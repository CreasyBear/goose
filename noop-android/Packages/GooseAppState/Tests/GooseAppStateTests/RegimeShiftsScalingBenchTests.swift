import Dispatch
import GooseAppState
import XCTest

final class RegimeShiftsScalingBenchTests: XCTestCase {
    func testNinetyToSevenHundredTwentyDays() {
        let daysPerRegime = 15
        let noise: [Float] = [-0.5, 0.5, -0.25, 0.25, 0]
        func values(days: Int, step: Float) -> [Float] {
            (0..<days).map { day in
                58 + Float(day / daysPerRegime % 2) * step + noise[day % noise.count]
            }
        }

        let short = values(days: 90, step: 12)
        let long = values(days: 720, step: 12)
        for input in [short, long] {
            let shifts = RegimeShifts.detect(values: input, metric: .hrv, maxShifts: .max)
            XCTAssertEqual(shifts.map(\.dayIndex).sorted(),
                           Array(stride(from: daysPerRegime, to: input.count, by: daysPerRegime)))
        }
        XCTAssertTrue(RegimeShifts.detect(values: values(days: 720, step: 0), metric: .hrv, maxShifts: .max).isEmpty)

        // Batch calls to amortize the clock read. Best of interleaved trials reduces scheduling noise.
        let batch = 80
        func microsecondsPerCall(_ input: [Float]) -> Double {
            let start = DispatchTime.now().uptimeNanoseconds
            var detected = 0
            for _ in 0..<batch {
                detected += RegimeShifts.detect(values: input, metric: .hrv, maxShifts: .max).count
            }
            let elapsed = DispatchTime.now().uptimeNanoseconds - start
            XCTAssertEqual(detected, batch * (input.count / daysPerRegime - 1))
            return Double(elapsed) / Double(batch * 1_000)
        }

        var shortBest = Double.infinity
        var longBest = Double.infinity
        for _ in 0..<7 {
            shortBest = min(shortBest, microsecondsPerCall(short))
            longBest = min(longBest, microsecondsPerCall(long))
        }
        let ratio = longBest / shortBest
        print("RegimeShifts scaling 90d → 720d: \(shortBest) µs → \(longBest) µs, \(ratio)x")
        XCTAssertLessThanOrEqual(ratio, 9)
    }
}
