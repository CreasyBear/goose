import Foundation
import GooseBiohack
import StrandAnalytics
import StrandCore
import WhoopProtocol
import WhoopStore

public enum DiagnosticsQuery: Sendable {
    case sample
    case unavailable
    /// Ordered by StoreReader. Never combine different straps into a motion trace.
    case motion(store: WhoopStore, sources: [String], day: PkLocalDate, zone: TimeZone, now: Int64)
}

public typealias DiagnosticsRead = DiagnosticsProjection

public struct DiagnosticsProjection: Sendable {
    /// Store, transport and fixture availability come from the host. A saved ECG
    /// remains readable when there is no live link or recording permission.
    public struct Access: Sendable {
        public let sample: Bool
        public let archive: Bool
        public let live: Bool
        public let reviewLog: Bool

        public init(sample: Bool, sourcesAllowed: Bool, fixture: Bool, consent: Bool, hasLog: Bool) {
            self.sample = sample
            archive = !sample && sourcesAllowed
            live = archive && !fixture && consent
            reviewLog = live && hasLog
        }
    }

    public enum Missing: Sendable { case sample, unavailable, future, noSignal }
    public let source: String?
    public let alternateSource: Bool
    public let missing: Missing?
    public let count: Int?
    public let samples: [GravitySample]
    public let coefficients: [Double]
    public let cadenceHz: Double?
    public let rateHz: Double?
    public let interrupted: Bool

    static func empty(_ reason: Missing) -> Self {
        Self(source: nil, alternateSource: false, missing: reason, count: reason == .noSignal ? 0 : nil,
             samples: [], coefficients: [], cadenceHz: nil, rateHz: nil, interrupted: false)
    }

    /// Only the most recent uninterrupted stretch has a meaningful rate or cadence.
    static func motion(source: String, alternateSource: Bool, rows: [GravitySample]) -> Self {
        var stretch = [GravitySample]()
        var count = 0
        var interrupted = false
        for row in rows {
            guard row.x.isFinite, row.y.isFinite, row.z.isFinite else {
                stretch.removeAll(keepingCapacity: true)
                interrupted = true
                continue
            }
            if let last = stretch.last, row.ts <= last.ts || row.ts - last.ts > 2 || row.unit != last.unit {
                interrupted = true
                stretch.removeAll(keepingCapacity: true)
            }
            stretch.append(row)
            count += 1
        }
        guard !stretch.isEmpty else { return .empty(.noSignal) }
        let samples = Array(stretch.suffix(600))
        let span = (samples.last?.ts ?? 0) - (samples.first?.ts ?? 0)
        let rate = span > 0 ? Double(samples.count - 1) / Double(span) : nil
        let values = samples.map(\.z)
        let mean = values.reduce(0, +) / Double(values.count)
        let centered = values.map { $0 - mean }
        let energy = centered.reduce(0) { $0 + $1 * $1 }
        var lags: [Double] = []
        var cadence: Double?
        if centered.count >= 20, energy.isFinite, energy > 1e-9 {
            for lag in 0..<16 {
                var sum = 0.0
                for index in 0..<(centered.count - lag) {
                    sum += centered[index] * centered[index + lag]
                }
                lags.append(min(1, max(-1, sum / energy)))
            }
            if let rate, let peak = (2..<(lags.count - 1)).first(where: {
                lags[$0] > 0.2 && lags[$0] >= lags[$0 - 1] && lags[$0] >= lags[$0 + 1]
            }) {
                cadence = rate / Double(peak)
            }
        }
        return Self(source: source, alternateSource: alternateSource, missing: nil, count: count, samples: samples,
                    coefficients: lags, cadenceHz: cadence, rateHz: rate, interrupted: interrupted)
    }
}

public func diagnostics(_ request: DiagnosticsQuery) async throws -> DiagnosticsRead {
    try Task.checkCancellation()
    switch request {
    case .sample: return .empty(.sample)
    case .unavailable: return .empty(.unavailable)
    case let .motion(store, sources, day, zone, now):
        let window = DoseDueSlots.logicalDayWindow(day, zone: .timeZone(zone))
        guard now >= window.start else { return .empty(.future) }
        let stop = Int(min(window.end - 1, now))
        for source in sources where !source.isEmpty {
            try Task.checkCancellation()
            let rows = try await store.gravitySamples(deviceId: source, from: stop - 3_600, to: stop, limit: 200_000)
            try Task.checkCancellation()
            if !rows.isEmpty {
                return .motion(source: source, alternateSource: source != sources.first, rows: rows)
            }
        }
        return .empty(sources.isEmpty ? .unavailable : .noSignal)
    }
}
