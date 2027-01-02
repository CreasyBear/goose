import Foundation
import StrandAnalytics

public enum RegimeShifts {
    public struct Shift: Equatable, Sendable {
        public let metric: GooseTrendMetric
        /// Index of the first observed day in the new regime, including gaps in the original series.
        public let dayIndex: Int
        public let preMean: Double
        public let postMean: Double
        public let pooledSD: Double
        /// Absolute mean jump divided by pooled SD, saturated when pooled SD is effectively zero.
        public let snr: Double
    }

    public static func detect(for series: TrendsSnapshot.Series) -> [Shift] {
        detect(values: series.values.values, metric: series.metric, maxShifts: series.days <= 30 ? 1 : 2)
    }

    /// The shifts of a series without the rest and sick days, which are in neither of the two levels.
    public static func detect(for series: TrendsSnapshot.Series, in trends: TrendsSnapshot) -> [Shift] {
        detect(values: trends.compared(series.values.values, from: series.startDayIso), metric: series.metric,
               maxShifts: series.days <= 30 ? 1 : 2)
    }

    /// Returns shifts ranked by descending SNR, breaking ties by earliest day.
    /// Missing or nonfinite values are excluded from segmentation but retain their original day positions.
    public static func detect(values: [Float], metric: GooseTrendMetric, maxShifts: Int = 2) -> [Shift] {
        guard maxShifts > 0 else { return [] }

        var finiteValues: [Double] = []
        var dayIndices: [Int] = []
        finiteValues.reserveCapacity(values.count)
        dayIndices.reserveCapacity(values.count)
        for (index, value) in values.enumerated() where value.isFinite {
            finiteValues.append(Double(value))
            dayIndices.append(index)
        }

        let segments = PeltDetector.detect(finiteValues, minSegmentLength: 7).segments
        var shifts: [Shift] = []
        for (previous, next) in zip(segments, segments.dropFirst()) {
            let jump = abs(next.mean - previous.mean)
            let pooledSD = sqrt((previous.stdDev * previous.stdDev + next.stdDev * next.stdDev) * 0.5)
            guard jump > max(2.0 * pooledSD, 1e-6) else { continue }
            let snr = pooledSD > 1e-6 ? jump / pooledSD : Double.greatestFiniteMagnitude
            shifts.append(Shift(
                metric: metric,
                dayIndex: dayIndices[next.start],
                preMean: previous.mean,
                postMean: next.mean,
                pooledSD: pooledSD,
                snr: snr
            ))
        }
        shifts.sort { $0.snr == $1.snr ? $0.dayIndex < $1.dayIndex : $0.snr > $1.snr }
        return Array(shifts.prefix(maxShifts))
    }
}
