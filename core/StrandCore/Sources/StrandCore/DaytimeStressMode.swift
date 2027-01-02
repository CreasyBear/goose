import Foundation
import StrandAnalytics
import WhoopProtocol
import WhoopStore

/// Process-level reuse of the resolved daytime-stress lens, keyed on the inputs that can change it.
@MainActor
public final class StressLensCache {
    public static let shared = StressLensCache()

    private var key: String?
    private var mode: DaytimeStress.ScoringMode?
    private var inFlight: (key: String, task: Task<DaytimeStress.ScoringMode, Never>)?

    public func resolve(_ candidate: String,
                        fold: @escaping @Sendable () async -> DaytimeStress.ScoringMode) async -> DaytimeStress.ScoringMode {
        if let mode, key == candidate { return mode }
        if let inFlight, inFlight.key == candidate { return await inFlight.task.value }
        let task = Task { @MainActor in await fold() }
        inFlight = (key: candidate, task: task)
        let resolved = await task.value
        if inFlight?.key == candidate { inFlight = nil }
        key = candidate
        mode = resolved
        return resolved
    }

    public func clear() {
        key = nil
        mode = nil
        inFlight = nil
    }
}

/// The one foreground-surface resolver for daytime-stress scoring.
public enum DaytimeStressMode {
    private static let baselineHistoryDays = 30

    /// The first day of the baseline of `dayKey`, which ends the day before it.
    static func firstBaselineDay(for dayKey: String) -> String { HealthspanWindow.dayKey(dayKey, plus: -baselineHistoryDays) }

    /// DST-safe `HostTimeZone` personal daytime stress resolver. `leavingOut` are the rest and sick days of those 30, which
    /// are in no baseline (`CoreRead.daysLeftOut`).
    public static func selected(repo: some DaytimeStressSource, dayKey: String,
                                personalBaseline: Bool, leavingOut: Set<String> = []) async -> DaytimeStress.ScoringMode {
        guard personalBaseline else { return .dayRelative }
        guard let todayStart = GooseDay(iso: dayKey)?.span?.lowerBound else { return .dayRelative }
        let oldestKey = firstBaselineDay(for: dayKey)
        let spanStart = GooseDay(iso: oldestKey)?.span?.lowerBound ?? (todayStart - baselineHistoryDays * 86_400)
        let spanEnd = todayStart - 1
        let fingerprint = await repo.hrFingerprintUnion(from: spanStart, to: spanEnd)
        let cacheKey = "\(repo.stressSourceId)|\(todayStart)|\(HostTimeZone.currentIdentifier)|\(fingerprint)"
            + leavingOut.sorted().map { "|" + $0 }.joined()
        return await StressLensCache.shared.resolve(cacheKey) {
            var aggregates: [(hr: Double?, rmssd: Double?)] = []
            aggregates.reserveCapacity(baselineHistoryDays)
            for back in stride(from: baselineHistoryDays, through: 1, by: -1) {
                let dKey = HealthspanWindow.dayKey(dayKey, plus: -back)
                guard !leavingOut.contains(dKey), let date = GooseDay(iso: dKey), let span = date.span else { continue }
                let from = span.lowerBound, to = span.upperBound - 1
                let dayTz = HostTimeZone.offsetSec(forEpoch: from)
                let dayHR = date.only(await repo.hrSamples(from: from, to: to, limit: 200_000)) { $0.ts }
                // A day off the wrist is a gap, and after enough of them the baseline is too old to use (`Baselines`).
                guard !dayHR.isEmpty else { aggregates.append((hr: nil, rmssd: nil)); continue }
                let dayRR = DaytimeStress.daytimeRMSSDScoringEnabled
                    ? date.only(await repo.rrIntervals(from: from, to: to, limit: 200_000)) { $0.ts } : []
                aggregates.append(
                    DaytimeStress.dayDaytimeAggregate(hr: dayHR, rr: dayRR, tzOffsetSeconds: dayTz)
                )
            }
            return DaytimeStress.scoringModeFromAggregates(aggregates)
        }
    }
}

/// The reads the daytime stress score needs, answered by Apple's `Repository` and by the core's `StoreReader`.
public protocol DaytimeStressSource: Sendable {
    var stressSourceId: String { get }
    func hrFingerprintUnion(from: Int, to: Int) async -> String
    func hrSamples(from: Int, to: Int, limit: Int) async -> [HRSample]
    func rrIntervals(from: Int, to: Int, limit: Int) async -> [RRInterval]
    func gravitySamplesUnion(from: Int, to: Int, limit: Int) async -> [GravitySample]
}

extension StoreReader: DaytimeStressSource {
    public var stressSourceId: String { activeDeviceId }
}
