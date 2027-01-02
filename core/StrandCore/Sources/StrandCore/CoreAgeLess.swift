import Foundation
import StrandAnalytics
import WhoopStore

public enum CoreAgeLess {
    public struct Output: Encodable, Sendable {
        public var sampleEstimate: SampleEstimate? = nil
        public var error: String? = nil
        public var weeks: [Week]
        public var today: String
        public var gapNights: Int?
        public var gapMissingMask: Double?
        /// What the wearer has to enter before there is an age: `birthDate`, `sex`, or both. There are no weeks then, and
        /// the page asks for it by name. Empty with both given: no weeks then means too few nights (`gapNights`).
        public var missing: [BodyDetail] = []
    }
    /// An evaluated example has no recorded week or night count. It never enters the weekly series.
    public struct SampleEstimate: Encodable, Sendable {
        public let day: String
        public let age: Double
        public let actualAge: Double
        public let pace: Double
        public let measures: [Measure]

        public init(day: String, result: HealthspanEngine.Result, pace: Double, sex: HealthspanEngine.Sex) {
            self.day = day
            age = result.healthspanAge
            actualAge = result.chronologicalAge
            self.pace = pace
            measures = result.contributions.map { input in
                let scale = HealthspanEngine.barScale(input.component, age: result.chronologicalAge, sex: sex)
                return Measure(component: input.component.rawValue, value: input.value,
                               years: input.value == nil ? nil : input.years, target: input.target,
                               low: scale.range.lowerBound, high: scale.range.upperBound,
                               position: input.value.map(scale.position), targetPosition: scale.position(input.target),
                               trendRising: nil, trendBetter: nil)
            }
        }
    }

    public struct Week: Encodable, Sendable {
        public var day: String
        public var provisional: Bool
        public var coveredDays: Int
        public var age: Double
        public var actualAge: Double
        public var delta: Double
        public var pace: Double?
        public var paceClass: String?
        public var projectedAge: Double?
        public var narrative: String
        public var helper: String?
        public var lever: String?
        public var levers: [Lever]
        public var leversYears: Double?
        public var domains: [Domain]
    }
    public struct Lever: Encodable, Sendable { public var component: String; public var current: Double; public var next: Double; public var years: Double }
    public struct Domain: Encodable, Sendable { public var domain: String; public var years: Double; public var measures: [Measure] }
    public struct Measure: Encodable, Sendable {
        public var component: String
        public var value: Double?
        public var years: Double?
        public var target: Double?
        public var low: Double
        public var high: Double
        public var position: Double?
        public var targetPosition: Double?
        public var trendRising: Bool?
        public var trendBetter: Bool?
        /// The days of the half year that `value` rests on; for strength its sessions, for VO₂max its readings. Nil when nobody counted.
        public var count: Int? = nil
    }

    public struct Reader: HealthspanSeriesReading, Sendable {
        public let reader: StoreReader
        public let now: Date
        public init(reader: StoreReader, now: Date) {
            self.reader = reader
            self.now = now
        }
        public func healthspanSeries(key: String, days: Int?) async -> [(day: String, value: Double)] {
            let to = StoreReader.localDayKey(now)
            let from = days.map { HealthspanWindow.dayKey(to, plus: -$0) } ?? "0000-01-01"
            let selectedSource = reader.sourceIDs(for: .imported).first?.value ?? MetricResolver.whoopSource
            return await reader.exploreSeries(key: key, source: selectedSource, from: from, to: to,
                                              dailyRows: [], suppressedSleepWakeDays: [])
        }
    }

    /// Healthspan weeks are computed records. A matching import key must never
    /// supply an age, or patch holes in another device's weekly inputs.
    private struct Weeks: HealthspanSeriesReading {
        let today: String
        var series: [String: [String: Double]] = [:]

        init(reader: StoreReader, today: String) async throws {
            self.today = today
            var claimed = Set<String>()
            let anchors = [DailyAnalysis.healthspanAgeKey, DailyAnalysis.healthspanGapNightsKey]
            for id in reader.computedReadIds {
                var owned = Set<String>()
                for key in anchors + DailyAnalysis.healthspanWeeklyKeys.filter({ !anchors.contains($0) }) {
                    if !anchors.contains(key) && owned.isEmpty { break }
                    try Task.checkCancellation()
                    let points = try await reader.store.metricSeries(deviceId: id, key: key, from: "0001-01-01", to: today)
                    for point in points where point.value.isFinite && !claimed.contains(point.day) {
                        if anchors.contains(key) { owned.insert(point.day) }
                        if owned.contains(point.day) { series[key, default: [:]][point.day] = point.value }
                    }
                }
                claimed.formUnion(owned)
            }
        }

        func healthspanSeries(key: String, days: Int?) async -> [(day: String, value: Double)] {
            let from = days.map { HealthspanWindow.dayKey(today, plus: -$0) } ?? "0001-01-01"
            return (series[key] ?? [:]).filter { $0.key >= from }
                .map { (day: $0.key, value: $0.value) }.sorted { $0.day < $1.day }
        }
    }

    /// `age` and `sex` as the wearer entered them, 0 and "" when they did not. The targets are those of men or of women,
    /// so any other sex, or none, is missing here (`HealthspanEngine.Sex`), as the pass has it too. Neither stands in for it.
    public static func snapshot(reader: StoreReader, age: Int, sex: String, now: Date = Date()) async -> Output {
        let today = GooseDay(of: now).iso
        guard let source = try? await Weeks(reader: reader, today: today) else {
            return Output(error: "storeFailed", weeks: [], today: today)
        }
        let gap = await HealthspanSnapshot.gap(repo: source)
        let known = HealthspanEngine.Sex(profileValue: sex)
        var nothing = Output(weeks: [], today: today, gapNights: gap?.nights, gapMissingMask: gap?.missingMask)
        if age <= 0 { nothing.missing.append(.birthDate) }
        if known == nil { nothing.missing.append(.sex) }
        guard age > 0, let known, let snapshot = await HealthspanSnapshot.load(repo: source, age: age, sex: known) else {
            return nothing
        }
        return Output(weeks: snapshot.weeks.map(week), today: today, gapNights: gap?.nights, gapMissingMask: gap?.missingMask)
    }

    private static func week(_ w: HealthspanWeek) -> Week {
        let levers = w.levers
        var after = w.inputs
        for l in levers { after.set(l.component, l.newValue) }
        let leversYears = levers.isEmpty ? nil : HealthspanEngine.compute(after).map { $0.deltaYears - w.result.deltaYears }
        let narrative = HealthspanEngine.narrative(result: w.result, pace: w.pace, levers: levers)
        let recent = w.recentResult
        let domains = HealthspanDomain.allCases.map { d -> Domain in
            let measures = HealthspanEngine.Component.allCases.filter { $0.domain == d }.map { c -> Measure in
                let contribution = w.result.contributions.first { $0.component == c }
                let scale = HealthspanEngine.barScale(c, age: w.inputs.age, sex: w.inputs.sex)
                let value = w.inputs.value(c)
                var trend: HealthspanEngine.Trend?
                if let wc = contribution, let wv = wc.value,
                   let rc = recent?.contributions.first(where: { $0.component == c }), let rv = rc.value {
                    trend = HealthspanEngine.trend(windowValue: wv, recentValue: rv, windowYears: wc.years, recentYears: rc.years)
                }
                return Measure(component: c.rawValue, value: value,
                               years: contribution?.value == nil ? nil : contribution?.years,
                               target: contribution?.target, low: scale.range.lowerBound, high: scale.range.upperBound,
                               position: value.map(scale.position), targetPosition: contribution.map { scale.position($0.target) },
                               trendRising: trend?.rising, trendBetter: trend?.better, count: w.counts[c])
            }
            return Domain(domain: d.rawValue, years: w.result.years(in: d), measures: measures)
        }
        return Week(day: w.day, provisional: w.isProvisional, coveredDays: w.counts[.sleepDuration] ?? w.coveredDays,
                    age: w.result.healthspanAge, actualAge: w.result.chronologicalAge, delta: w.result.deltaYears,
                    pace: w.pace, paceClass: w.pace.map { "\(HealthspanEngine.PaceClass(pace: $0))" },
                    projectedAge: w.pace.map { HealthspanEngine.projectedAge(currentAge: w.result.healthspanAge, pace: $0) },
                    narrative: "\(narrative.kind)", helper: narrative.helper?.rawValue, lever: narrative.lever?.rawValue,
                    levers: levers.map { Lever(component: $0.component.rawValue, current: $0.currentValue,
                                               next: $0.newValue, years: $0.years) },
                    leversYears: leversYears, domains: domains)
    }
}
