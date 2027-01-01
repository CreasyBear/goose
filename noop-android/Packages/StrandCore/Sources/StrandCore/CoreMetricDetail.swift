import Foundation
import StrandAnalytics
import WhoopStore

/// The detail page of one measure on Android, as iOS `MetricDetailView` reads it (`MetricDetailInsights`).
package enum CoreMetricDetail {
    package struct Insights: Encodable, Sendable {
        package let n: Int
        package let mean: Double?
        package let min: Double?
        package let max: Double?
        package let delta: Double?
        package let pctChange: Double?
        package let direction: Int
        package let correlations: [Correlation]
        /// The days `mean` rests on are `n`, and these are the ones of the window before it. Rest and sick days are in
        /// neither; `min` and `max` are of every day the chart shows. A mean rests on `needed` of them at least, and `delta` needs
        /// both.
        package let previousN: Int
        /// `MeanStretch` for the length of the window, or for what is measured by hand.
        package let needed: Int
        /// The rest and sick days could not be read, so there is no mean and no change. The page says "Not loaded".
        package let notLoaded: Bool
    }

    package struct Correlation: Encodable, Sendable {
        package let key: String
        package let source: String
        package let title: String
        package let category: String
        package let r: Double
        package let n: Int
    }

    /// Every catalog series of one reader. `lastDay` is in it because the series end on the day they were read.
    private struct SeriesKey: Equatable, Sendable {
        let revision: Int
        let activeDeviceId: String
        let registeredWhoopIds: [String]
        let lastDay: String
    }

    private static let catalogMemo = StoreMemo<SeriesKey, [String: [(day: String, value: Double)]]>()

    /// `windowDays` is the length of the window the page shows. Without it the days from its first reading to its last count,
    /// which are never more. The whole history (`isAll`) is as long as it goes back.
    ///
    /// `revision` changes with each write to the store of `reader`, and the series that the correlations need are remembered as long
    /// as it stays the same. nil says that nobody counts the writes: then they are read each time.
    package static func insights(reader: StoreReader, catalogKey: String, catalogSource: String,
                                series: [(day: String, value: Double)], windowed given: [(day: String, value: Double)],
                                isAll: Bool, windowDays: Int? = nil, revision: Int?, now: Date = Date()) async -> Insights {
        let windowed = windowDays.map { isAll ? given : MetricDetailInsights.last($0, of: given) } ?? given
        let length = windowDays ?? MetricDetailInsights.span(windowed)
        let previous = MetricDetailInsights.previousWindow(series: series, windowed: windowed, isAll: isAll, days: length)
        var leftOut: Set<String>? = []
        if let last = windowed.last?.day, let first = (previous.first ?? windowed.first)?.day {
            leftOut = try? await CoreRead.daysLeftOut(from: first, to: last, reader: reader)
        }
        func compared(_ points: [(day: String, value: Double)]) -> [Double] {
            leftOut.map { out in points.filter { !out.contains($0.day) }.map(\.value) } ?? []
        }
        let shown = ComparisonEngine.stat(windowed.map(\.value))
        let cmp = ComparisonEngine.compare(current: compared(windowed), previous: compared(previous))
        let stat = cmp.current
        let needed = (MetricCatalog.measuredByHand.contains(catalogKey) ? MeanStretch.byHand(days: length) : MeanStretch(days: length)).daysNeeded
        let hasDelta = cmp.current.n >= needed && cmp.previous.n >= needed
        let all = await catalogSeries(reader: reader, revision: revision, now: now)
        let others = MetricCatalog.all
            .filter { !($0.key == catalogKey && $0.source == catalogSource) }
            .compactMap { descriptor -> (metric: MetricDescriptor, series: [(day: String, value: Double)])? in
                guard let s = all[descriptor.id], !s.isEmpty else { return nil }
                return (descriptor, s)
            }
        let rows = MetricDetailInsights.correlations(metricKey: catalogKey, windowed: windowed, others: others)
        return Insights(n: stat.n, mean: stat.n >= needed ? stat.mean : nil, min: shown.n > 0 ? shown.min : nil,
                        max: shown.n > 0 ? shown.max : nil, delta: hasDelta ? cmp.delta : nil,
                        pctChange: hasDelta ? cmp.pctChange : nil, direction: hasDelta ? cmp.direction : 0,
                        correlations: rows.map { Correlation(key: $0.key, source: $0.source, title: $0.title,
                                                             category: $0.category, r: $0.r, n: $0.n) },
                        previousN: cmp.previous.n, needed: needed, notLoaded: leftOut == nil)
    }

    private static func catalogSeries(reader: StoreReader, revision: Int?, now: Date) async
        -> [String: [(day: String, value: Double)]] {
        let from = StoreReader.localDayKey(now.addingTimeInterval(-4000 * 86_400))
        let to = StoreReader.localDayKey(now.addingTimeInterval(86_400))
        let key = revision.map { SeriesKey(revision: $0, activeDeviceId: reader.activeDeviceId,
                                           registeredWhoopIds: reader.registeredWhoopIds, lastDay: to) }
        if let key, let hit = catalogMemo.value(for: key, in: reader.store) { return hit }
        let days = await CoreRead.dailyRows(from: from, to: to, reader: reader)
        var byID: [String: [(day: String, value: Double)]] = [:]
        // Stored stress is not the measured waking mean. Never correlate it as daytime stress.
        for descriptor in MetricCatalog.all where descriptor.id != "my-whoop:stress" {
            byID[descriptor.id] = await reader.exploreSeries(key: descriptor.key, source: descriptor.source,
                                                             from: from, to: to, dailyRows: days,
                                                             suppressedSleepWakeDays: [])
        }
        if let key { catalogMemo.keep(byID, for: key, in: reader.store) }
        return byID
    }
}

extension CoreMetricDetail {
    package enum SeriesError: Error { case invalidRange, unknownMetric, unavailable }

    /// A catalog identifier includes its partition. In particular, Mi Band stress and
    /// daytime stress share a key but neither a scale nor a measurement method.
    package static func series(reader: StoreReader, metric: MetricDescriptor, from: String, to: String,
                              now: Date, personalBaseline: Bool = true) async throws -> [CoreRead.Point] {
        guard let first = CivilDate(iso: from), let last = CivilDate(iso: to), first <= last else {
            throw SeriesError.invalidRange
        }
        guard MetricCatalog.metric(key: metric.key, source: metric.source) == metric else {
            throw SeriesError.unknownMetric
        }
        try Task.checkCancellation()
        if metric.source == MetricCatalog.combinedStepsSource {
            return try await CoreRead.seriesChecked(.steps, from: from, to: to, reader: reader, now: now)
        }
        if metric.source != "my-whoop" {
            let rows = try await reader.store.metricSeries(deviceId: metric.source, key: metric.key, from: from, to: to)
            return rows.filter { $0.value.isFinite }.map { CoreRead.Point(day: $0.day, value: $0.value) }
                .sorted { $0.day < $1.day }
        }
        if metric.key == "stress" {
            // The stored 'stress' column is a different signal. The measured waking
            // mean already has the 0...3 scale, including a genuine zero.
            var points: [CoreRead.Point] = []
            for offset in 0...first.days(to: last) {
                try Task.checkCancellation()
                guard let date = first.addingDays(offset) else { throw SeriesError.invalidRange }
                let day = await CoreStress.day(reader: reader, personalBaseline: personalBaseline,
                                               day: date.iso, now: now)
                guard day.error == nil else { throw SeriesError.unavailable }
                if let value = day.dayMean, (0...3).contains(value) {
                    points.append(.init(day: date.iso, value: value, isOpen: date.iso == LogicalDay.key(now)))
                }
            }
            return points
        }
        let key: CoreRead.Metric? = switch metric.key {
        case "recovery": .charge
        case "strain": .effort
        case "sleep_performance": .rest
        case "hrv": .hrv
        case "rhr": .restingHr
        case "sleep_total_min": .sleepMinutes
        case "resp_rate": .respRate
        case "skin_temp": .skinTemp
        case "spo2": .spo2
        default: nil
        }
        if let key {
            let points = try await CoreRead.seriesChecked(key, from: from, to: to, reader: reader, now: now)
            return points.filter { $0.value.isFinite }
        }
        let rows = try await CoreRead.dailyRowsChecked(from: from, to: to, reader: reader)
        let values = await reader.exploreSeries(key: metric.key, source: metric.source, from: from, to: to,
                                                dailyRows: rows, suppressedSleepWakeDays: [])
        let open = try await CoreRead.openDays(reader: reader, now: now)
        let isSteps = metric.key == "steps" || metric.key == "steps_est"
        let openDay = isSteps ? open.strainDay : (metric.category == "Rest" ? open.nightDay : nil)
        return values.filter { $0.value.isFinite }.map {
            CoreRead.Point(day: $0.day, value: $0.value, isOpen: $0.day == openDay)
        }
    }
}
