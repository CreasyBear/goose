// `today/GooseSourceMerge.kt` is the Kotlin twin: the same rules in the same order, so one set of samples merges to
// the same days on both platforms whatever order the feeds arrived in.

/// One source's daily value for one metric.
public struct MetricSample: Codable, Sendable, Hashable {
    public var dayIso: String
    public var metric: GooseMetricKind
    public var value: Double
    public var provenance: MetricProvenance

    public init(dayIso: String, metric: GooseMetricKind, value: Double, provenance: MetricProvenance) {
        self.dayIso = dayIso
        self.metric = metric
        self.value = value
        self.provenance = provenance
    }
}

/// The value one day keeps for one metric, exactly as its source reported it.
public struct MergedMetric: Codable, Sendable, Hashable {
    public let dayIso: String
    public let metric: GooseMetricKind
    public let value: Double
    public let provenance: MetricProvenance
    /// False for every SDNN value: it is kept under its own name and is never the day's HRV, also when the day has no other.
    public let isHeadline: Bool
    /// How many valid samples competed for this slot. The value is the winner's alone, never a sum or a mean of them.
    public let candidateCount: Int

    /// True when the value may enter the metric's baseline. HRV baselines are RMSSD, so no SDNN value ever qualifies.
    public var isBaselineEligible: Bool { metric != .hrv || provenance.method == .rmssd }
}

public enum SourceMergeRejection: String, Codable, Sendable, Hashable, CaseIterable {
    case invalidDay = "INVALID_DAY", nonFinite = "NON_FINITE", unitMismatch = "UNIT_MISMATCH", methodMissing = "METHOD_MISSING",
         methodNotApplicable = "METHOD_NOT_APPLICABLE"
}

/// A sample the merge refused, untouched, with the reason.
public struct RejectedSample: Codable, Sendable, Hashable {
    public let sample: MetricSample
    public let reason: SourceMergeRejection
}

public struct SourceMergeResult: Codable, Sendable, Hashable {
    /// One entry per day, metric and HRV method, ordered by day, then `GooseMetricKind`, then RMSSD before SDNN.
    public let merged: [MergedMetric]
    public let rejected: [RejectedSample]

    /// The value a day shows for a metric. For HRV that is an RMSSD or nothing.
    public func headline(dayIso: String, metric: GooseMetricKind) -> MergedMetric? {
        var low = 0, high = merged.count
        while low < high {
            let mid = (low + high) / 2
            if SourceMergePolicy.utf8Precedes(merged[mid].dayIso, dayIso) { low = mid + 1 } else { high = mid }
        }
        while low < merged.count, merged[low].dayIso == dayIso {
            if merged[low].metric == metric && merged[low].isHeadline { return merged[low] }
            low += 1
        }
        return nil
    }

    /// The values that may enter a metric's baseline, oldest day first. For HRV these are RMSSD only.
    func baselinePool(_ metric: GooseMetricKind) -> [MergedMetric] {
        merged.filter { $0.metric == metric && $0.isBaselineEligible }
    }

    /// The SDNN values, held apart, with their provenance intact.
    public var isolated: [MergedMetric] { merged.filter { !$0.isHeadline } }
}

/// Per day and per metric, one source wins and the rest are dropped: the live strap, then the WHOOP archive, then
/// Apple Health or Health Connect, then a file import. Nothing is averaged, summed or converted, so two feeds reporting
/// the same day never count twice. RMSSD and SDNN are separate slots: an SDNN value never competes with, replaces or
/// joins an RMSSD one, and does not stand in for one that is missing (the owner, 24 Dec 2026).
public enum SourceMergePolicy {
    public static func merge(_ samples: [MetricSample]) -> SourceMergeResult {
        var slots: [Int: Slot] = [:]
        var rejected: [RejectedSample] = []
        for sample in samples {
            guard let day = dayNumber(sample.dayIso) else {
                rejected.append(RejectedSample(sample: sample, reason: .invalidDay))
                continue
            }
            if let reason = refusal(sample) {
                rejected.append(RejectedSample(sample: sample, reason: reason))
                continue
            }
            let key = (day * metricCount + ordinal(sample.metric)) * methodSlots + methodOrdinal(sample.provenance.method)
            if var slot = slots[key] {
                slot.candidateCount += 1
                if outranks(sample, slot.winner) { slot.winner = sample }
                slots[key] = slot
            } else {
                slots[key] = Slot(winner: sample, candidateCount: 1)
            }
        }
        let merged = slots.keys.sorted().map { key -> MergedMetric in
            let slot = slots[key]!
            return MergedMetric(dayIso: slot.winner.dayIso, metric: slot.winner.metric, value: slot.winner.value,
                                provenance: slot.winner.provenance, isHeadline: slot.winner.provenance.method != .sdnn,
                                candidateCount: slot.candidateCount)
        }
        return SourceMergeResult(merged: merged, rejected: rejected.sorted(by: rejectedPrecedes))
    }

    /// True when two samples would compete for one slot: the same day, the same metric and, for HRV, the same method.
    package static func compete(_ a: MetricSample, _ b: MetricSample) -> Bool {
        a.dayIso == b.dayIso && a.metric == b.metric && a.provenance.method == b.provenance.method
    }

    private struct Slot {
        var winner: MetricSample
        var candidateCount: Int
    }

    private static let metricCount = GooseMetricKind.allCases.count
    private static let methodSlots = HrvMethod.allCases.count + 1

    private static func refusal(_ sample: MetricSample) -> SourceMergeRejection? {
        if !sample.value.isFinite { return .nonFinite }
        if sample.provenance.unit != sample.metric.unit { return .unitMismatch }
        if sample.metric == .hrv { return sample.provenance.method == nil ? .methodMissing : nil }
        return sample.provenance.method == nil ? nil : .methodNotApplicable
    }

    /// A total order on a slot's candidates: source tier, then the later measurement, then fixed tie-breaks down to the
    /// value's bits, so the winner never depends on input order.
    private static func outranks(_ a: MetricSample, _ b: MetricSample) -> Bool {
        let pa = a.provenance, pb = b.provenance
        if pa.source.precedenceTier != pb.source.precedenceTier { return pa.source.precedenceTier < pb.source.precedenceTier }
        if pa.measuredAtEpochSec != pb.measuredAtEpochSec { return pa.measuredAtEpochSec > pb.measuredAtEpochSec }
        if pa.source != pb.source { return ordinal(pa.source) < ordinal(pb.source) }
        if pa.deviceId != pb.deviceId { return optionalPrecedes(pa.deviceId, pb.deviceId) }
        return a.value.bitPattern < b.value.bitPattern
    }

    private static func rejectedPrecedes(_ a: RejectedSample, _ b: RejectedSample) -> Bool {
        if a.reason != b.reason { return ordinal(a.reason) < ordinal(b.reason) }
        let sa = a.sample, sb = b.sample, pa = sa.provenance, pb = sb.provenance
        if sa.dayIso != sb.dayIso { return utf8Precedes(sa.dayIso, sb.dayIso) }
        if sa.metric != sb.metric { return ordinal(sa.metric) < ordinal(sb.metric) }
        if pa.method != pb.method { return methodOrdinal(pa.method) < methodOrdinal(pb.method) }
        if pa.source != pb.source { return ordinal(pa.source) < ordinal(pb.source) }
        if pa.unit != pb.unit { return ordinal(pa.unit) < ordinal(pb.unit) }
        if pa.measuredAtEpochSec != pb.measuredAtEpochSec { return pa.measuredAtEpochSec < pb.measuredAtEpochSec }
        if pa.deviceId != pb.deviceId { return optionalPrecedes(pa.deviceId, pb.deviceId) }
        return sa.value.bitPattern < sb.value.bitPattern
    }

    private static func ordinal<T: CaseIterable & Equatable>(_ value: T) -> Int {
        var index = 0
        for candidate in T.allCases {
            if candidate == value { return index }
            index += 1
        }
        return index
    }

    private static func methodOrdinal(_ method: HrvMethod?) -> Int { method.map { ordinal($0) + 1 } ?? 0 }

    /// nil sorts before any id; ids compare by UTF-8 bytes, which no locale or platform string order can change.
    private static func optionalPrecedes(_ a: String?, _ b: String?) -> Bool {
        guard let a else { return b != nil }
        guard let b else { return false }
        return utf8Precedes(a, b)
    }

    static func utf8Precedes(_ a: String, _ b: String) -> Bool { a.utf8.lexicographicallyPrecedes(b.utf8) }

    /// `yyyy-MM-dd` of a real calendar day as the integer `yyyyMMdd`; nil for anything else.
    static func dayNumber(_ iso: String) -> Int? {
        let bytes = Array(iso.utf8)
        guard bytes.count == 10, bytes[4] == dash, bytes[7] == dash else { return nil }
        var fields = [0, 0, 0], field = 0
        for (index, byte) in bytes.enumerated() {
            if index == 4 || index == 7 {
                field += 1
                continue
            }
            guard byte >= zero, byte <= zero + 9 else { return nil }
            fields[field] = fields[field] * 10 + Int(byte - zero)
        }
        let year = fields[0], month = fields[1], day = fields[2]
        guard (1...12).contains(month), day >= 1 else { return nil }
        let leap = year % 4 == 0 && (year % 100 != 0 || year % 400 == 0)
        let length = month == 2 ? (leap ? 29 : 28) : [4, 6, 9, 11].contains(month) ? 30 : 31
        guard day <= length else { return nil }
        return year * 10_000 + month * 100 + day
    }

    private static let dash = UInt8(ascii: "-"), zero = UInt8(ascii: "0")
}
