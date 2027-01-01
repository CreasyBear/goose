public enum BaselineExclusionReason: CaseIterable, Sendable {
    case fever, illnessSignal, restMode
}

/// Inclusive YYYY-MM-DD wake days. For illness, startDay is the first day covered
/// by the pre-night signal. An open window is evaluated as of the queried night.
public struct BaselineExclusionWindow: Sendable {
    public let startDay: String
    public let endDay: String?
    public let reason: BaselineExclusionReason

    public init(startDay: String, endDay: String?, reason: BaselineExclusionReason) {
        self.startDay = startDay
        self.endDay = endDay
        self.reason = reason
    }

    fileprivate func contains(_ day: String) -> Bool {
        startDay <= day && (endDay.map { day <= $0 } ?? true)
    }
}

public struct BaselineExclusionSet: Sendable {
    public static let empty = BaselineExclusionSet()
    private let loggedFeverDays: Set<String>
    private let windows: [BaselineExclusionWindow]

    public init(loggedFeverDays: Set<String> = [], windows: [BaselineExclusionWindow] = []) {
        self.loggedFeverDays = loggedFeverDays.filter { ChargeProvenanceKeys.isoEpochDay($0) != nil }
        self.windows = windows.filter { window in
            guard ChargeProvenanceKeys.isoEpochDay(window.startDay) != nil else { return false }
            guard let end = window.endDay else { return true }
            return ChargeProvenanceKeys.isoEpochDay(end) != nil && window.startDay <= end
        }
    }

    func includingLoggedFeverDays(_ days: Set<String>) -> Self {
        days.isEmpty ? self : Self(loggedFeverDays: loggedFeverDays.union(days), windows: windows)
    }

    public func isExcluded(day: String) -> Bool {
        !reasons(forDay: day).isEmpty
    }

    /// Overlapping windows report each reason once, in declaration order.
    package func reasons(forDay day: String) -> [BaselineExclusionReason] {
        if windows.isEmpty { return loggedFeverDays.contains(day) ? [.fever] : [] }
        guard ChargeProvenanceKeys.isoEpochDay(day) != nil else { return [] }
        var reasons = Set(windows.lazy.filter { $0.contains(day) }.map(\.reason))
        if loggedFeverDays.contains(day) { reasons.insert(.fever) }
        return BaselineExclusionReason.allCases.filter(reasons.contains)
    }
}
