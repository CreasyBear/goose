import Foundation
import StrandAnalytics

/// How far along the way to the goal weight the wearer is (owner, 2026-11-10), read from the smoothed weight trend,
/// never from one weigh-in, so a heavy morning does not knock a stage off. The way has five stages: the start,
/// a quarter, half, three quarters and the goal. Holding has no way; it says whether the trend sits within a
/// kilogram of the starting weight, and since when.
package enum DietProgress {
    package enum Stage: String, CaseIterable, Sendable, Codable {
        case start, quarter, half, threeQuarter, goal

        /// The share of the way at which the stage is reached.
        package var threshold: Double {
            switch self {
            case .start: 0
            case .quarter: 0.25
            case .half: 0.5
            case .threeQuarter: 0.75
            case .goal: 1
            }
        }
    }

    package struct Way: Equatable, Sendable {
        package var goal: DietPlan.Goal
        package var startKg: Double
        package var trendKg: Double
        package var goalKg: Double
        /// 0 to 1 of the way done.
        package var fraction: Double
        package var stage: Stage
        /// Kilograms moved toward the goal, and still to go (both never negative).
        package var doneKg: Double
        package var leftKg: Double
    }

    package struct Hold: Equatable, Sendable {
        package var startKg: Double
        package var trendKg: Double
        package var inRange: Bool
        /// Whole weeks the trend has stayed within range up to today; zero when out of range.
        package var weeksInRange: Int
    }

    /// Recomposition (owner, 2026-11-10): the weight should stay about where it was while fat goes down and
    /// strength goes up. Each line is nil when there is nothing to read it from.
    package struct Recomp: Equatable, Sendable {
        package var startKg: Double
        package var trendKg: Double
        /// The trend sits within `recompBandKg` of the start.
        package var weightSteady: Bool
        /// Change of body fat in percentage points since the plan began (negative is down).
        package var bodyFatChange: Double?
        /// Change of the waist in centimetres since the plan began, used when there is no body fat measurement.
        package var waistChangeCm: Double?
        /// Change of strength in percent since the plan began, from the main lifts' estimated maximum.
        package var strengthChangePercent: Double?

        /// Fat (or the waist) going down and strength going up: the two signs recomposition is working.
        package var working: Bool {
            let fatDown = (bodyFatChange.map { $0 < -0.3 } ?? waistChangeCm.map { $0 < -0.5 }) ?? false
            let stronger = strengthChangePercent.map { $0 > 1 } ?? false
            return weightSteady && fatDown && stronger
        }
    }

    package enum Progress: Equatable, Sendable {
        case way(Way)
        case hold(Hold)
        case recomp(Recomp)
    }

    /// Kilograms either side of the starting weight that still count as steady during recomposition.
    package static let recompBandKg: Double = 1.5

    /// Change from the first two readings on or after the plan's start to the latest two; nil with fewer than four, because both
    /// sides are measured by hand (`MeanStretch`).
    static func change(_ series: [(day: String, value: Double)], since startDay: String) -> Double? {
        let inPlan = series.filter { $0.day >= startDay && $0.value.isFinite }.sorted { $0.day < $1.day }.map(\.value)
        let side = MeanStretch.byHand(days: inPlan.count), first = inPlan.prefix(side.daysNeeded)
        let last = inPlan.dropFirst(first.count).suffix(side.daysNeeded)
        return side.mean(Array(last)).flatMap { now in side.mean(Array(first)).map { now - $0 } }
    }

    /// Kilograms either side of the starting weight that still count as holding.
    package static let holdBandKg: Double = 1

    /// Nil with one weigh-in or none (`MeanStretch.readingsByHand`), or for losing or gaining without a goal weight (there is no
    /// way to draw then). The start is the weight that the wearer's plan was made with.
    /// `bodyFat` and `waist` are (day, value) readings; `strengthChangePercent` comes from the training history.
    package static func resolve(plan: DietPlan, goalWeightKg: Double?, weighIns: [(day: String, kg: Double)],
                               bodyFat: [(day: String, value: Double)] = [], waist: [(day: String, value: Double)] = [],
                               strengthChangePercent: Double? = nil) -> Progress? {
        let samples = weighIns.compactMap { w in HostTimeZone.noon(forDayKey: w.day).map { (date: $0, value: w.kg) } }
            .filter { $0.value.isFinite && $0.value > 0 }.sorted { $0.date < $1.date }
        let smoothed = WeightTrendSummary.smoothedSeries(samples)
        guard let trend = smoothed.last?.value, smoothed.count >= MeanStretch.readingsByHand else { return nil }
        let start = plan.startWeightKg
        switch plan.goal {
        case .recomp:
            return .recomp(Recomp(startKg: start, trendKg: trend, weightSteady: abs(trend - start) <= recompBandKg,
                                  bodyFatChange: change(bodyFat, since: plan.startDay),
                                  waistChangeCm: change(waist, since: plan.startDay),
                                  strengthChangePercent: strengthChangePercent))
        case .maintain:
            let inRange = abs(trend - start) <= holdBandKg
            var weeks = 0
            if inRange, let last = smoothed.last?.date {
                let outside = smoothed.last { abs($0.value - start) > holdBandKg }?.date
                // Counted from the plan's start at the earliest: weeks before the plan were not holding it.
                let planStart = HostTimeZone.noon(forDayKey: plan.startDay) ?? .distantPast
                let since = max(outside ?? smoothed.first?.date ?? last, planStart)
                weeks = Int(last.timeIntervalSince(since) / (7 * 86_400))
            }
            return .hold(Hold(startKg: start, trendKg: trend, inRange: inRange, weeksInRange: weeks))
        case .lose, .gain:
            guard let goal = goalWeightKg, abs(goal - start) > 0.1 else { return nil }
            let direction: Double = plan.goal == .lose ? -1 : 1
            let total = (goal - start) * direction
            guard total > 0 else { return nil }
            let done = ((trend - start) * direction).clamped(0, total)
            let fraction = done / total
            let stage = Stage.allCases.last { fraction + 1e-9 >= $0.threshold } ?? .start
            return .way(Way(goal: plan.goal, startKg: start, trendKg: trend, goalKg: goal, fraction: fraction,
                            stage: stage, doneKg: done, leftKg: max(0, total - done)))
        }
    }
}
