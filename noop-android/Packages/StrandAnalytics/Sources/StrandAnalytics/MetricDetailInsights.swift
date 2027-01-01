import Foundation

/// What a metric's detail page reads besides its chart, shared by iOS (`MetricDetailView`) and the Android core:
/// the window before the visible one, the statistics and change over it, and the catalog measures that moved with
/// the metric. Pure, so both platforms show the same numbers from the same series.
package enum MetricDetailInsights: Sendable {
    /// One measure that moved together with the page's metric over the visible window.
    package struct Correlation: Equatable, Sendable {
        package let key: String
        package let source: String
        package let title: String
        package let category: String
        package let r: Double
        package let n: Int

        package init(key: String, source: String, title: String, category: String, r: Double, n: Int) {
            self.key = key
            self.source = source
            self.title = title
            self.category = category
            self.r = r
            self.n = n
        }
    }

    /// The measures each score is worked out from, by catalog key.
    static let scoreInputs: [String: Set<String>] = [
        "recovery": ["hrv", "rhr", "resp_rate", "skin_temp", "sleep_performance"],
        "stress": ["hrv", "rhr"],
    ]

    /// Whether one of the two keys is a score and the other one of its inputs, in either order.
    static func isScoreAndInput(_ a: String, _ b: String) -> Bool {
        (scoreInputs[a]?.contains(b) ?? false) || (scoreInputs[b]?.contains(a) ?? false)
    }

    /// The readings of the `days` days immediately before the visible window, from the full [series] (ascending by day). They
    /// are never older than that, so a gap in the record is a gap and not a window from months ago. Without `days` it is as long
    /// as the days that the visible one spans. Empty for the all-history view or when nothing lies in those days.
    package static func previousWindow(series: [(day: String, value: Double)], windowed: [(day: String, value: Double)],
                                      isAll: Bool, days: Int? = nil) -> [(day: String, value: Double)] {
        guard !isAll, let first = windowed.first?.day, let firstDay = ChargeProvenanceKeys.isoEpochDay(first) else { return [] }
        let from = ChargeProvenanceKeys.isoDay(fromEpochDay: firstDay - (days ?? span(windowed)))
        return series.filter { from <= $0.day && $0.day < first }
    }

    /// The days from the first reading to the last, both counted. 0 without a reading.
    package static func span(_ points: [(day: String, value: Double)]) -> Int {
        guard let first = points.first.flatMap({ ChargeProvenanceKeys.isoEpochDay($0.day) }),
              let last = points.last.flatMap({ ChargeProvenanceKeys.isoEpochDay($0.day) }) else { return 0 }
        return last - first + 1
    }

    /// The readings of the last `days` days of a window, up to its newest reading. A caller that hands over a day too many does
    /// not get a mean that rests on it.
    package static func last(_ days: Int, of windowed: [(day: String, value: Double)]) -> [(day: String, value: Double)] {
        guard let last = windowed.last.flatMap({ ChargeProvenanceKeys.isoEpochDay($0.day) }) else { return windowed }
        let from = ChargeProvenanceKeys.isoDay(fromEpochDay: last - days + 1)
        return windowed.filter { from <= $0.day }
    }

    /// The catalog measures whose daily values moved with [windowed] (|r| at least 0.30 over at least ten shared
    /// days), strongest first, at most six.
    package static func correlations(metricKey: String, windowed: [(day: String, value: Double)],
                                    others: [(metric: MetricDescriptor, series: [(day: String, value: Double)])])
        -> [Correlation] {
        let myDays = Set(windowed.map(\.day))
        guard !myDays.isEmpty else { return [] }
        var rows: [Correlation] = []
        for entry in others {
            if isScoreAndInput(metricKey, entry.metric.key) { continue }
            let otherWindowed = entry.series.filter { myDays.contains($0.day) }
            let pairs = CorrelationEngine.alignByDay(windowed, otherWindowed)
            guard pairs.count >= 10, let c = CorrelationEngine.pearson(pairs), abs(c.r) >= 0.3 else { continue }
            rows.append(Correlation(key: entry.metric.key, source: entry.metric.source, title: entry.metric.title,
                                    category: entry.metric.category, r: c.r, n: c.n))
        }
        rows.sort { abs($0.r) > abs($1.r) }
        return Array(rows.prefix(6))
    }
}
