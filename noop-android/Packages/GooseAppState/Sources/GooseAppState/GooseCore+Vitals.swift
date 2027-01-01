import Foundation
import StrandAnalytics
import StrandCore

/// The reader and the clock must belong to the same admitted session.
public struct DayQuery: Sendable {
    public let reader: StoreReader
    public let day: String
    public let now: Date
    public let sample: Bool

    public init(reader: StoreReader, day: String, now: Date, sample: Bool) {
        self.reader = reader
        self.day = day
        self.now = now
        self.sample = sample
    }
}

public typealias HealthMonitorRead = HealthMonitorProjection
public struct HealthMonitorProjection: Sendable {
    package static func load(_ query: DayQuery) async throws -> Self { try await healthMonitor(query) }
    public let day: String
    public let sample: Bool
    public let measurements: CoreRead.Day?
    public let ranges: [String: UsualRange]
}

public func healthMonitor(_ query: DayQuery) async throws -> HealthMonitorRead {
    let day = try await CoreRead.dayChecked(query.day, reader: query.reader, now: query.now)
    var ranges: [String: UsualRange] = [:]
    let metrics: [(String, CoreRead.Metric)] = [
        ("hrv", .hrv), ("rhr", .restingHr), ("resp", .respRate), ("temp", .skinTemp)
    ]
    for (id, metric) in metrics {
        try Task.checkCancellation()
        ranges[id] = try await UsualRange.read(metric, before: query.day, reader: query.reader)
    }
    return HealthMonitorRead(day: query.day, sample: query.sample, measurements: day, ranges: ranges)
}

public struct StressQuery: Sendable {
    public let day: DayQuery
    public let personalBaseline: Bool

    public init(day: DayQuery, personalBaseline: Bool) {
        self.day = day
        self.personalBaseline = personalBaseline && !day.sample
    }
}

public typealias StressRead = StressProjection
public struct StressProjection: Sendable {
    package static func load(_ query: StressQuery) async throws -> Self { try await stress(query) }
    public let day: String
    public let sample: Bool
    public let output: CoreStress.Output
}

public enum VitalsReadError: Error { case unavailable }

public func stress(_ query: StressQuery) async throws -> StressRead {
    let day = query.day
    let output = await CoreStress.day(reader: day.reader, personalBaseline: query.personalBaseline,
                                      day: day.day, now: day.now)
    try Task.checkCancellation()
    guard output.error == nil else { throw VitalsReadError.unavailable }
    return StressRead(day: day.day, sample: day.sample, output: output)
}

public struct HealthspanQuery: Sendable {
    public let day: DayQuery
    public init(day: DayQuery) { self.day = day }
}

public typealias HealthspanRead = HealthspanProjection
public struct HealthspanProjection: Sendable {
    package static func load(_ query: HealthspanQuery) async throws -> Self { try await healthspan(query) }
    public let day: String
    public let sample: Bool
    public let profile: BodyDetails
    public let snapshot: CoreAgeLess.Output
    public let nights: [CoreRead.Point]
}

public func healthspan(_ query: HealthspanQuery) async throws -> HealthspanRead {
    let q = query.day
    let profile = try CoreAnalysis.bodyDetailsChecked(from: q.reader.store)
    var output = await CoreAgeLess.snapshot(reader: q.reader, age: profile.ageYears ?? 0,
                                            sex: profile.sex ?? "", now: q.now)
    try Task.checkCancellation()
    guard output.error == nil else { throw VitalsReadError.unavailable }
    if q.sample { output.sampleEstimate = sampleHealthspanEstimate(reader: q.reader, day: q.day) }
    let from = HealthspanWindow.dayKey(q.day, plus: 1 - HealthspanWindow.ageWindowDays)
    let nights = try await CoreRead.seriesChecked(.sleepMinutes, from: from, to: q.day, reader: q.reader, now: q.now)
    return HealthspanRead(day: q.day, sample: q.sample, profile: profile, snapshot: output,
                          nights: nights.filter { !$0.isOpen && $0.value.isFinite && $0.value > 0 })
}

/// Admission is explicit at the two hosts. The store must also contain the matching
/// Area 5 input record. A base sample or another day gets no example.
public func sampleHealthspanEstimate(reader: StoreReader, day: String) -> CoreAgeLess.SampleEstimate? {
    guard let input = GooseSamplePerson.sampleHealthspanSource(from: reader.store), input.day == day,
          let sex = HealthspanEngine.Sex(rawValue: input.sex), let value = input.evaluate(),
          value.result.isComplete else { return nil }
    return .init(day: day, result: value.result, pace: value.paceOfAging, sex: sex)
}
